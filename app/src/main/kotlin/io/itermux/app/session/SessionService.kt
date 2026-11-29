package io.itermux.app.session

import io.itermux.app.tr
import io.itermux.app.trf

import android.Manifest
import android.app.*
import android.annotation.SuppressLint
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.Network
import android.net.Uri
import android.os.*
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import io.itermux.app.*
import io.itermux.app.data.Host
import io.itermux.app.data.hasSameLoginAs
import io.itermux.app.data.installedPlugins
import io.itermux.app.data.prefersMosh
import io.itermux.app.data.sessionLogin
import io.itermux.app.desktop.DesktopConnection
import io.itermux.app.desktop.DesktopRegistry
import io.itermux.app.voice.VoiceConnection
import io.itermux.app.voice.VoiceReadyOutcome
import io.itermux.app.voice.VoiceRegistry
import io.itermux.desktop.AudioRoute
import io.itermux.desktop.VoiceBackend
import io.itermux.desktop.VoiceMode
import io.itermux.ssh.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.update
import java.util.UUID

/** The translation key of the notification title: English needs its own singular. */
internal fun sessionCountKey(count: Int): String = if (count == 1) "1 个会话" else "%d 个会话"

// The caller supplies SDK_INT, so both inlined flags are gated by their real platform version.
@SuppressLint("InlinedApi")
internal fun sessionForegroundType(sdk: Int, microphone: Boolean): Int {
    val base = if (sdk >= 34) ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE else 0
    return if (sdk >= 30 && microphone) base or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE else base
}

class SessionService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val mutableSessions = MutableStateFlow<List<TerminalConnection>>(emptyList())
    val sessions = mutableSessions.asStateFlow()
    val pendingSharedImages = MutableStateFlow<List<Uri>>(emptyList())
    private val binder = LocalBinder()
    private var foreground = false
    private var foregroundType = 0
    /** Prevents tight Android 14+ FGS microphone upgrade retry loops after a SecurityException until the next foreground/start. */
    private var micFgsDenied = false
    private lateinit var journal: SessionJournal
    private lateinit var restoration: Job
    private lateinit var wakeLock: PowerManager.WakeLock
    private val stateWatchers = mutableMapOf<String, Job>()
    /** The agent notification each session shows now, by session id; see [AgentAlerts]. */
    private val alerts = mutableMapOf<String, AgentAlerts.Kind>()
    /** The session the app's terminal page shows, which needs no notification while the app is in sight. */
    private var viewing: String? = null
    private var appVisible = false
    private var networkCallback: ConnectivityManager.NetworkCallback? = null
    /** What the ongoing notification said when last posted; see [notice]. */
    private var postedNotice: List<String>? = null
    private val app get() = application as ItermuxApp
    private val notifications get() = getSystemService(NotificationManager::class.java)
    /** Remote desktops, one per host; see [DesktopRegistry]. */
    internal val desktops by lazy { DesktopRegistry(app, scope) { scope.launch { watchDesktops() } } }
    private var desktopWatcher: Job? = null
    /** Active `agy /voice` audio bridge (single live call across the app); see [VoiceRegistry]. */
    internal val voices by lazy {
        VoiceRegistry(
            app = app,
            scope = scope,
            tmuxSessionsForHost = { host ->
                mutableSessions.value.filter { it.host.hasSameLoginAs(host) && it.mode == SessionMode.TMUX && it.state.value.active }
                    .map { it.remoteSessionName }
            },
            onChange = { scope.launch { watchVoices() } },
        )
    }
    private var voiceWatcher: Job? = null
    inner class LocalBinder : Binder() { val service get() = this@SessionService }
    override fun onBind(intent: Intent?) = binder
    override fun onCreate() {
        super.onCreate()
        journal = SessionJournal(this)
        wakeLock = getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Roamtty:SSH").apply { setReferenceCounted(false) }
        refreshLanguage()
        watchNetwork()
        // A session that goes takes its notification with it.
        scope.launch {
            sessions.collect { list -> (alerts.keys - list.map { it.id }.toSet()).forEach(::withdrawAlert) }
        }
        app.appSettings().registerOnSharedPreferenceChangeListener(settingListener)
        restoration = scope.launch {
            val usedNumbers = mutableMapOf<String, MutableSet<Int>>()
            // Read Room before the journal: an editor records a legacy card's source before saving its new target.
            val hosts = app.database.hosts().observe().first().associateBy { it.id }
            mutableSessions.value = journal.read().mapNotNull { entry ->
                hosts[entry.hostId]?.let { saved ->
                    val host = entry.restoreHost(saved)
                    val used = usedNumbers.getOrPut(host.id) { mutableSetOf() }
                    val number = entry.sessionNumber.takeIf { it > 0 && it !in used } ?: nextSessionNumber(used)
                    used.add(number)
                    newConnection(host, entry.mode, credentials = null, id = entry.id, title = entry.title,
                        sessionNumber = number, remoteSessionName = entry.remoteSessionName, external = entry.external,
                        lastAgentStatus = entry.agentStatus, name = entry.name).also { it.sourceConfirmed = entry.sourceConfirmed }
                }
            }
            saveSessions()
        }
    }
    fun refreshLanguage() {
        notifications.createNotificationChannels(listOf(
            // Android shows a foreground service's notification; since Android 13 the user may turn this channel off and
            // the service, and the connections, carry on.
            NotificationChannel(CHANNEL, tr("后台连接"), NotificationManager.IMPORTANCE_LOW)
                .apply { description = tr("让 SSH 在后台保持连接。关掉这个类别只是不显示通知，连接不受影响。") },
            NotificationChannel(WAITING_CHANNEL, tr("Agent 等你确认"), NotificationManager.IMPORTANCE_HIGH)
                .apply { description = tr("Agent 停下来请求权限或提问时提醒") },
            // A finished turn waits in the shade without a sound; the user can raise it in the system settings.
            NotificationChannel(DONE_CHANNEL, tr("Agent 已完成"), NotificationManager.IMPORTANCE_LOW)
                .apply { description = tr("Agent 做完一轮（运行超过 1 分钟）时提醒") },
        ))
        if (foreground) { postedNotice = null; refreshNotification() }
    }
    suspend fun awaitRestoration() { restoration.join() }
    private fun saveSessions() = journal.save(mutableSessions.value)
    private fun find(id: String) = mutableSessions.value.find { it.id == id }
    /** Confirms the exact address and account displayed for an older card, before it can send any SSH command. */
    fun confirmSource(id: String, target: Host): Boolean {
        val card = find(id) ?: return false
        if (!card.host.hasSameLoginAs(target)) return false
        card.sourceConfirmed = true
        saveSessions()
        return true
    }

    private fun remove(id: String) = mutableSessions.update { list -> list.filterNot { it.id == id } }

    /**
     * A session on [host]; restored entries have no [credentials] and stay disconnected until [reconnect].
     * Callbacks capture the host, never another connection: a reconnect's replacement would otherwise keep the
     * connection it replaced (and its terminal buffer) alive, chaining every reconnect of the session.
     */
    private fun newConnection(host: Host, mode: SessionMode, credentials: Credentials?, id: String, title: String,
        sessionNumber: Int, remoteSessionName: String, external: Boolean, lastAgentStatus: AgentStatus?,
        preferMosh: Boolean = false, name: String = "") = TerminalConnection(
        host, mode, credentials, app.pins, scope, id, title, name,
        sessionNumber = sessionNumber,
        remoteSessionName = remoteSessionName,
        external = external,
        onRename = ::saveSessions,
        onHostSystemDetected = { updateHostSystem(host, it) },
        preferMosh = preferMosh,
        onPluginsDetected = { updatePlugins(host, it) },
        onDesktopDetected = { updateDesktop(host, it) },
        lastAgentStatus = lastAgentStatus,
        onAgentReport = ::saveSessions,
        antigravityMic = { voices.activeMicEndpoint(host) },
    )
    /**
     * Opens a new local entry. TMUX mode allocates a fresh remote session name, unless [attach] names a tmux session
     * already on the server to attach as it is.
     */
    suspend fun open(host: Host, mode: SessionMode, credentials: Credentials, preferMosh: Boolean = host.prefersMosh,
        attach: String? = null): TerminalConnection {
        awaitRestoration()
        check(mutableSessions.value.count { it.host.id == host.id } < MAX_SESSIONS_PER_HOST) {
            trf("每台主机最多保留 %d 个会话，请先关闭这台主机的旧会话", MAX_SESSIONS_PER_HOST)
        }
        val connection = newConnection(host, if (attach != null) SessionMode.TMUX else mode, credentials,
            id = UUID.randomUUID().toString(), title = attach.orEmpty(),
            sessionNumber = nextSessionNumber(mutableSessions.value.filter { it.host.id == host.id }.map { it.sessionNumber }),
            remoteSessionName = attach ?: if (mode == SessionMode.TMUX) Tmux.newSessionName() else Tmux.LEGACY_SESSION,
            external = attach != null, lastAgentStatus = null, preferMosh = preferMosh)
        mutableSessions.value += connection
        track(connection)
        return connection
    }

    private suspend fun updateHostSystem(host: Host, system: HostSystem) {
        app.database.hosts().updateSystem(
            host.id, host.address, host.port, host.username, system.name)
    }

    private suspend fun updatePlugins(host: Host, plugins: Set<HostPlugin>) {
        app.database.hosts().updatePlugins(
            host.id, host.address, host.port, host.username, HostPlugin.encode(plugins))
    }

    internal suspend fun updateDesktop(host: Host, desktop: HostDesktop) {
        app.database.hosts().updateDesktop(host.id, host.address, host.port, host.username, desktop.desktop, System.currentTimeMillis())
    }

    /** Opens (or returns) [host]'s desktop and keeps the service in the foreground while it lives. */
    internal fun openDesktop(host: Host, password: String, passphrase: String, width: Int, height: Int, dpi: Int): DesktopConnection {
        val connection = desktops.open(host, password, passphrase, width, height, dpi)
        if (voices.live.isNotEmpty()) connection.setVoiceMuted(true)
        ContextCompat.startForegroundService(this, Intent(this, SessionService::class.java))
        watchDesktops()
        return connection
    }

    /** Starts a voice bridge (`agy` or `codex`) on [host], upgrades FGS to microphone type, and mutes remote desktop audio. */
    internal fun startVoice(
        host: Host,
        sessionId: String,
        password: String,
        passphrase: String,
        mode: VoiceMode,
        route: AudioRoute,
        backend: VoiceBackend = VoiceBackend.AGY,
        ownerTmuxSession: String? = null,
        readCodexThread: (suspend () -> String?)? = null,
        onReady: (VoiceMode, Int) -> VoiceReadyOutcome,
    ): VoiceConnection {
        micFgsDenied = false
        val connection = voices.start(host, sessionId, password, passphrase, mode, route, backend, ownerTmuxSession, readCodexThread, onReady)
        syncDesktopAudioForVoice()
        ContextCompat.startForegroundService(this, Intent(this, SessionService::class.java))
        watchVoices()
        return connection
    }

    internal fun stopVoice(hostId: String) {
        voices.close(hostId)
        syncDesktopAudioForVoice()
        refreshNotification()
    }

    private fun watchVoices() {
        voiceWatcher?.cancel()
        syncDesktopAudioForVoice()
        voiceWatcher = scope.launch {
            val all = voices.connections.value.values.toList()
            if (all.isEmpty()) {
                syncDesktopAudioForVoice()
                refreshNotification()
                return@launch
            }
            refreshNotification()
            merge(*all.map { it.ui.map { u -> u.inCall }.distinctUntilChanged() }.toTypedArray()).collect {
                syncDesktopAudioForVoice()
                refreshNotification()
            }
        }
    }

    /** Auto-mutes remote desktop PiP audio while any voice call is active to protect hardware AEC. */
    private fun syncDesktopAudioForVoice() {
        val voiceActive = voices.live.isNotEmpty()
        desktops.connections.value.values.forEach { it.setVoiceMuted(voiceActive) }
    }

    private fun watchDesktops() {
        desktopWatcher?.cancel()
        desktopWatcher = scope.launch {
            val all = desktops.connections.value.values.toList()
            if (all.isEmpty()) { refreshNotification(); return@launch }
            merge(*all.map { it.phase }.toTypedArray()).collect { refreshNotification() }
        }
    }

    /** Keeps the foreground notification and wake lock in step with an active connection. */
    private fun track(connection: TerminalConnection) {
        ContextCompat.startForegroundService(this, Intent(this, SessionService::class.java))
        saveSessions()
        stateWatchers[connection.id] = scope.launch {
            launch { watchAgent(connection) }
            connection.state.collect { refreshNotification() }
        }
    }

    /** Notifies what [connection]'s agent reports from now on; the report it starts with was told of already. */
    private suspend fun watchAgent(connection: TerminalConnection) {
        var previous: AgentStatus? = null
        var first = true
        connection.lastAgentStatus.collect { current ->
            if (!first) when (val change = AgentAlerts.next(previous, current, alerts[connection.id])) {
                is AgentAlerts.Change.Show -> if (current != null) showAlert(connection, change.kind, current)
                AgentAlerts.Change.Withdraw -> withdrawAlert(connection.id)
                AgentAlerts.Change.Keep -> Unit
            }
            first = false
            previous = current
        }
    }

    /** Tells the user [connection]'s agent waits or finished; tapping it opens that session. */
    private fun showAlert(connection: TerminalConnection, kind: AgentAlerts.Kind, status: AgentStatus) {
        if (appVisible && connection.id == viewing) return
        // One the user turned off still replaces what the session showed, which is out of date now.
        if (!AgentAlerts.setting(this).allows(kind)) { withdrawAlert(connection.id); return }
        val title = AgentAlerts.title(kind, CodingAgent.fromCommand(status.agent) ?: connection.launchedAgent.value)
        val channel = if (kind == AgentAlerts.Kind.WAITING) WAITING_CHANNEL else DONE_CHANNEL
        val open = PendingIntent.getActivity(this, connection.id.hashCode(),
            Intent(this, MainActivity::class.java).putExtra(MainActivity.EXTRA_SESSION, connection.id),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        // The lock screen names the agent and the host, not the command or the answer.
        val public = NotificationCompat.Builder(this, channel).setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(title).setContentText(connection.host.name).build()
        val notification = NotificationCompat.Builder(this, channel).setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(title).setContentText(AgentAlerts.text(kind, connection.host.name, status))
            .setContentIntent(open).setAutoCancel(true).setShowWhen(true)
            .setPriority(if (kind == AgentAlerts.Kind.WAITING) NotificationCompat.PRIORITY_HIGH else NotificationCompat.PRIORITY_LOW)
            .setCategory(NotificationCompat.CATEGORY_STATUS)
            // A group of its own: without one, the system folds it into one bundle with the ongoing notification.
            .setGroup("$ALERT_GROUP${connection.id}")
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE).setPublicVersion(public).build()
        notifications.notify(connection.id, ALERT, notification)
        alerts[connection.id] = kind
    }

    /** Also cancels one an earlier run of the service left: sessions keep their ids in the journal. */
    private fun withdrawAlert(id: String) {
        alerts.remove(id)
        notifications.cancel(id, ALERT)
    }

    /** Turning a kind of notification off in the settings takes the ones shown away. */
    private val settingListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key != AgentAlerts.SETTING_KEY) return@OnSharedPreferenceChangeListener
        val setting = AgentAlerts.setting(this)
        alerts.filterValues { !setting.allows(it) }.keys.forEach(::withdrawAlert)
    }

    /** The session the app's terminal page shows, null for none: in sight, its notification goes and it gets none. */
    fun setViewing(id: String?) {
        viewing = id
        if (appVisible) id?.let(::withdrawAlert)
    }

    /** Whether the app is on screen; told by the activity, as the UI does not recompose once it is stopped. */
    fun setAppVisible(visible: Boolean) {
        appVisible = visible
        if (visible) {
            viewing?.let(::withdrawAlert)
            if (micFgsDenied) {
                micFgsDenied = false
                if (voices.live.isNotEmpty()) refreshNotification()
            }
        }
    }

    /**
     * Reconnects an existing journal entry, reattaching the same remote tmux session name.
     * Replaces the local transport object in place so the session list identity is preserved.
     */
    suspend fun reconnect(id: String, credentials: Credentials): TerminalConnection {
        awaitRestoration()
        val existing = find(id) ?: error(tr("会话不存在"))
        check(existing.sourceConfirmed) { tr("请先确认此会话的 SSH 登录目标。") }
        stateWatchers.remove(id)?.cancel()
        existing.disconnect()
        // Plugins may have been installed since this entry was created; keep the entry's mode.
        val current = app.database.hosts().find(existing.host.id) ?: existing.host
        val replacement = newConnection(existing.host, existing.mode, credentials, existing.id, existing.title.value,
            existing.sessionNumber, existing.remoteSessionName, existing.external, existing.lastAgentStatus.value,
            preferMosh = existing.host.sessionLogin(current).prefersMosh, name = existing.name.value)
        mutableSessions.value = mutableSessions.value.map { if (it.id == id) replacement else it }
        track(replacement)
        return replacement
    }

    /**
     * Drops the local connection without ending a remote tmux session. Use when deleting a host or clearing an
     * endpoint's trust: the dialog promises remote work keeps running. [forgetCard] removes the session list entry;
     * otherwise a tmux card stays so the user can reconnect.
     */
    fun disconnectLocal(id: String, forgetCard: Boolean = true) {
        val existing = find(id) ?: return
        stateWatchers.remove(id)?.cancel()
        voices.closeBySession(id)
        syncDesktopAudioForVoice()
        existing.disconnect()
        if (forgetCard || existing.external || existing.mode != SessionMode.TMUX) {
            remove(id)
        }
        saveSessions()
        refreshNotification()
    }

    /**
     * Ends a session outright: a tmux session is killed on the server first, with everything running in it, and the
     * card goes. A tmux session that cannot be reached keeps its card so it can still be ended later. A tmux session
     * that was already on the server is only detached: its card goes and it keeps running.
     */
    fun close(id: String) {
        val existing = find(id) ?: return
        stateWatchers.remove(id)?.cancel()
        voices.closeBySession(id)
        syncDesktopAudioForVoice()
        if (existing.external) {
            existing.disconnect()
            remove(id)
        } else if (existing.mode == SessionMode.TMUX && existing.state.value.phase == Phase.CONNECTED) {
            remove(id)
            scope.launch {
                if (!existing.killRemoteSession()) Log.w(CONNECTION_LOG_TAG, "close $id: remote tmux not ended")
                existing.disconnect()
            }
        } else {
            existing.disconnect()
            if (existing.mode != SessionMode.TMUX) remove(id)
        }
        saveSessions()
        refreshNotification()
    }
    fun forget(id: String) {
        val existing = find(id) ?: return
        check(!existing.state.value.active)
        stateWatchers.remove(id)?.cancel()
        // A transport that ended by itself still has service-scoped metadata/history observers.
        existing.disconnect()
        remove(id)
        saveSessions()
    }
    /**
     * Ends the remote tmux session of a closed entry over a separate login, then forgets the entry.
     * Returns null on success, else why the session may still be running (the entry is kept).
     */
    suspend fun terminate(id: String, credentials: Credentials, interaction: suspend (Prompt) -> List<String>?): String? {
        val existing = find(id) ?: return null
        check(!existing.state.value.active)
        if (!existing.sourceConfirmed) return tr("请先确认此会话的 SSH 登录目标。")
        return endRemoteSession(existing, credentials, interaction).also { if (it == null) forget(id) }
    }
    /**
     * Force delete: the entry goes at once, whatever the host does. Its tmux session is then ended over a login of its
     * own that answers no question, so returns null once it ended, else why it may still be running.
     */
    suspend fun forceDelete(id: String, credentials: Credentials): String? {
        val existing = find(id) ?: return null
        forget(id)
        if (existing.mode != SessionMode.TMUX || existing.external) return null
        if (!existing.sourceConfirmed) return tr("请先确认此会话的 SSH 登录目标。")
        return endRemoteSession(existing, credentials) { null }
    }
    /** Ends [existing]'s remote tmux session over a separate login: null once it ended, else why it may still run. */
    private suspend fun endRemoteSession(existing: TerminalConnection, credentials: Credentials, interaction: suspend (Prompt) -> List<String>?): String? {
        val ssh = JschSession(existing.host.target(SessionMode.SHELL), credentials, app.pins,
            interaction = interaction, connectTimeoutMs = 15_000)
        var status: Int? = null
        try {
            ssh.administer { remote ->
                var exit = remote.run(Tmux.killSessionScript(existing.remoteSessionName), 15_000) {}
                // A native Windows shell cannot run the POSIX script; its sessions live in psmux.
                if (exit != 0 && existing.host.installedPlugins?.contains(HostPlugin.PSMUX) == true)
                    exit = remote.runCommand(Psmux.killSessionCommand(existing.remoteSessionName), 15_000) {}
                status = exit
            }
        } finally { ssh.disconnect() }
        return when (val exit = status) {
            0 -> null
            null -> ssh.state.value.message.takeIf { it.isNotBlank() }?.let(::tr) ?: tr("无法连接服务器")
            else -> trf("tmux 退出码 %d", exit)
        }
    }
    /** Sockets bound to a lost network or frozen by a long sleep can look connected for minutes. */
    fun verifyConnections() {
        Log.i(CONNECTION_LOG_TAG, "verify ${mutableSessions.value.size} sessions")
        mutableSessions.value.forEach { it.verifyAlive() }
    }

    private fun watchNetwork() {
        var lastNetwork: Network? = null
        var activeNetwork: Network? = null
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                // The first callback reports the network the sessions already use.
                val changed = lastNetwork != null && lastNetwork != network
                Log.i(CONNECTION_LOG_TAG, "default network $network available, changed=$changed")
                lastNetwork = network
                activeNetwork = network
                if (changed) scope.launch { verifyConnections(); desktops.networkChanged(); voices.networkChanged() }
            }
            // No replacement network (airplane mode, Wi-Fi gone without mobile data) sends no onAvailable.
            override fun onLost(network: Network) {
                val lostActive = activeNetwork == network
                if (lostActive) activeNetwork = null
                Log.i(CONNECTION_LOG_TAG, "default network $network lost, active=$lostActive")
                scope.launch {
                    verifyConnections()
                    if (lostActive) voices.networkLost()
                }
            }
        }
        networkCallback = runCatching {
            getSystemService(ConnectivityManager::class.java).registerDefaultNetworkCallback(callback)
            callback
        }.getOrNull()
    }

    fun disconnectAll() { mutableSessions.value.forEach { it.disconnect() }; desktops.closeAll(); voices.closeAll(); refreshNotification() }
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        micFgsDenied = false
        val type = desiredForegroundType()
        startForegroundSafe(type)
        foreground = true
        postedNotice = notice()
        refreshNotification()
        return START_NOT_STICKY
    }

    private fun desiredForegroundType(): Int {
        val hasMicVoice = !micFgsDenied && voices.live.isNotEmpty() &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        return sessionForegroundType(Build.VERSION.SDK_INT, hasMicVoice)
    }

    private fun startForegroundSafe(type: Int) {
        val notif = notification()
        val applied = runCatching {
            ServiceCompat.startForeground(this, NOTIFICATION, notif, type)
            type
        }.getOrElse { e ->
            if (Build.VERSION.SDK_INT >= 34 && (type and ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE) != 0) {
                if (!micFgsDenied) Log.w(CONNECTION_LOG_TAG, "microphone FGS upgrade denied; staying on specialUse", e)
                micFgsDenied = true
            } else {
                Log.w(CONNECTION_LOG_TAG, "startForeground($type) failed", e)
            }
            val fallback = if (Build.VERSION.SDK_INT >= 34) ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE else 0
            runCatching { ServiceCompat.startForeground(this, NOTIFICATION, notif, fallback) }
                .onFailure { Log.w(CONNECTION_LOG_TAG, "startForeground fallback failed", it) }
            fallback
        }
        foregroundType = applied
    }

    private fun notification(): Notification {
        val live = desktops.live
        val liveVoice = voices.live
        // One live desktop: tapping goes back to it. Several: the app opens on its list, where each has its button.
        val desktopHost = if (liveVoice.isEmpty()) live.singleOrNull()?.host?.id else null
        val voiceSession = liveVoice.singleOrNull()?.sessionId
        val launch = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java).apply {
            if (voiceSession != null) putExtra(MainActivity.EXTRA_SESSION, voiceSession)
            else if (desktopHost != null) putExtra(MainActivity.EXTRA_DESKTOP_HOST, desktopHost)
        }, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val active = sessions.value.count { it.state.value.active }
        // Only the count: what needs the user comes as notifications of its own. Live voice/desktops get the line, by name.
        val text = when {
            liveVoice.isNotEmpty() -> trf("%s 语音通话中", liveVoice.first().host.name)
            live.size == 1 -> trf("%s 桌面 · 已连接", live[0].host.name)
            live.size > 1 -> trf("%d 个桌面已连接 · %s", live.size, live.joinToString("、") { it.host.name })
            else -> null
        }
        return NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_notification).setContentTitle(trf(sessionCountKey(active), active))
            .setContentText(text)
            .setOngoing(true).setSilent(true).setContentIntent(launch)
            // Kept apart from the agent notifications; see showAlert.
            .setGroup(ONGOING_GROUP)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE).build()
    }
    // This is a user-controlled SSH session, not a fixed-duration job. A timer would silently
    // break long connections again. Every inactive state, explicit disconnect and onDestroy release it.
    @SuppressLint("WakelockTimeout")
    private fun refreshNotification() {
        val active = sessions.value.any { it.state.value.active } || desktops.live.isNotEmpty() || voices.live.isNotEmpty()
        // A foreground notification alone does not keep the CPU running with the screen off.
        if (active && !wakeLock.isHeld) wakeLock.acquire()
        if (!active && wakeLock.isHeld) wakeLock.release()
        if (!active) {
            micFgsDenied = false
            if (foreground) { stopForeground(STOP_FOREGROUND_REMOVE); foreground = false; foregroundType = 0 }
            stopSelf()
            postedNotice = null
        } else if (foreground) {
            if (voices.live.isEmpty()) micFgsDenied = false
            val desiredType = desiredForegroundType()
            if (desiredType != foregroundType) {
                startForegroundSafe(desiredType)
                postedNotice = notice()
            } else if (notice() != postedNotice) {
                // Posted again only when what it says changes.
                notifications.notify(NOTIFICATION, notification())
                postedNotice = notice()
            }
        }
    }
    /** What the ongoing notification says: the live sessions, live desktops, and live voice calls by host; see [notification]. */
    private fun notice() = listOf(sessions.value.count { it.state.value.active }.toString()) +
        desktops.live.map { "d:${it.host.id}" } +
        voices.live.map { "v:${it.host.id}" }
    override fun onDestroy() {
        networkCallback?.let { runCatching { getSystemService(ConnectivityManager::class.java).unregisterNetworkCallback(it) } }
        mutableSessions.value.forEach { it.disconnect() }
        desktops.closeAll()
        voices.closeAll()
        app.appSettings().unregisterOnSharedPreferenceChangeListener(settingListener)
        scope.cancel()
        if (wakeLock.isHeld) wakeLock.release()
        super.onDestroy()
    }
    companion object {
        const val MAX_SESSIONS_PER_HOST = 8
        /** The ongoing notification's channel, which the settings page opens for the user to turn off. */
        const val CHANNEL = "ssh-sessions"
        private const val NOTIFICATION = 20
        /** Agent notifications share this id; each is tagged with its session's id. */
        private const val ALERT = 21
        private const val ALERT_GROUP = "agent-alert-"
        private const val ONGOING_GROUP = "ongoing"
        private const val WAITING_CHANNEL = "agent-waiting"
        private const val DONE_CHANNEL = "agent-done"
    }
}
