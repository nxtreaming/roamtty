package io.itermux.app.ui

import android.content.Context
import android.net.Uri
import android.os.Build
import android.view.WindowManager
import android.widget.Toast
import androidx.compose.foundation.pager.PagerState
import androidx.compose.runtime.Stable
import androidx.compose.runtime.State
import io.itermux.app.ItermuxApp
import io.itermux.app.data.Host
import io.itermux.app.data.hasSameLoginAs
import io.itermux.app.data.credentialsFor
import io.itermux.app.desktop.desktopFor
import io.itermux.app.data.logsInUnattended
import io.itermux.app.data.missingPrivateKey
import io.itermux.app.data.multiplexer
import io.itermux.app.data.needsTypedSecret
import io.itermux.app.data.newSessionMode
import io.itermux.app.data.sessionLogin
import io.itermux.app.desktop.DesktopConnection
import io.itermux.app.login.PendingPrompt
import io.itermux.app.session.AgentLaunch
import io.itermux.app.session.CodingAgent
import io.itermux.app.session.SessionService
import io.itermux.app.session.StartDirectory
import io.itermux.app.session.TerminalConnection
import io.itermux.app.tr
import io.itermux.app.trf
import io.itermux.app.voice.VoiceAudioEngine
import io.itermux.app.voice.VoiceConnection
import io.itermux.app.voice.VoiceReadyOutcome
import io.itermux.desktop.AudioRoute
import io.itermux.desktop.DesktopButton
import io.itermux.desktop.DesktopPhase
import io.itermux.desktop.DesktopProbe
import io.itermux.desktop.VoiceBackend
import io.itermux.desktop.VoiceMode
import io.itermux.ssh.ConnectionState
import io.itermux.ssh.Credentials
import io.itermux.ssh.HostSystem
import io.itermux.ssh.Phase
import io.itermux.ssh.SessionMode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * What [ItermuxScreen]'s pages and sheets ask for: sessions opened, closed and reconnected, desktops, files, plugins
 * and shared images. It reads what the screen collected (the bound service, sessions, hosts, desktops) as it is when
 * asked, and moves the screen through its [state].
 */
@Stable
internal class ScreenActions(
    private val app: ItermuxApp,
    private val context: Context,
    private val scope: CoroutineScope,
    private val state: ScreenState,
    private val homePager: PagerState,
    private val boundService: State<SessionService?>,
    private val openSessions: State<List<TerminalConnection>>,
    private val sessionStates: State<Map<String, ConnectionState>>,
    private val savedHosts: State<List<Host>>,
    private val openDesktops: State<Map<String, DesktopConnection>>,
    private val openVoices: State<Map<String, VoiceConnection>>,
    /** The desktop plugin's targets ("linux-x86_64", …), which tell the hosts it runs on. */
    private val desktopTargets: Set<String>,
    /** Asks for the notification permission when it is still missing; sessions run without it. */
    private val requestNotifications: () -> Unit,
) {
    private val service get() = boundService.value
    private val sessions get() = openSessions.value
    private val hosts get() = savedHosts.value

    fun toast(message: String) { Toast.makeText(context, message, Toast.LENGTH_LONG).show() }

    /** The bound service, or null after telling the user it is not ready yet. */
    private fun readyService(): SessionService? = service ?: run { toast(tr("会话服务尚未就绪，请稍后重试")); null }

    /** Refresh credentials and detected plugins only from the same SSH login. */
    fun savedHost(host: Host) = host.sessionLogin(hosts.firstOrNull { it.id == host.id })

    /** Whether [session] is connected, read from the collected states so the screen recomposes when it changes. */
    fun connected(session: TerminalConnection) = (sessionStates.value[session.id] ?: session.state.value).phase == Phase.CONNECTED

    /** A live session to the same endpoint already shows the host is up, without probing it. */
    fun hostConnected(host: Host) = service?.sessions?.value.orEmpty().any {
        it.host.endpointKey == host.endpointKey && it.state.value.phase == Phase.CONNECTED
    }

    /** Opens the detail page of the selected session's host; the host list when that host is gone. */
    fun showSessionHost() {
        val card = sessions.find { it.id == state.selected }
        if (card != null && card.sourceConfirmed && hosts.any { it.hasSameLoginAs(card.host) }) state.showHost(card.host.id)
        else state.page = AppPage.HOME
    }

    /** Leaves the terminal for the home page on its sessions tab. */
    fun leaveTerminal() {
        state.page = AppPage.HOME
        homePager.requestScrollToPage(0)
    }

    /** [open] shows the session once it connects; a reconnect from the session list stays on the list. */
    fun start(request: ConnectRequest, password: String = "", passphrase: String = "", open: Boolean = true) {
        val bound = readyService() ?: return
        requestNotifications()
        scope.launch {
            var credentials: Credentials? = null
            try {
                credentials = withContext(Dispatchers.IO) { app.vault.credentialsFor(request.host, password, passphrase) }
                request.terminateSessionId?.let { id ->
                    toast(trf("正在终止远端 %s 会话…", request.host.multiplexer.id))
                    val failure = bound.terminate(id, credentials) { prompt ->
                        val pending = PendingPrompt(prompt)
                        state.terminatePrompt = pending
                        try { pending.answer.await() } finally { if (state.terminatePrompt === pending) state.terminatePrompt = null }
                    }
                    toast(failure?.let { trf("未能终止远端会话：%s。长按卡片可强制删除", it) } ?: tr("远端 tmux 会话已终止，卡片已移除"))
                    return@launch
                }
                val session = bound.openFor(request, credentials)
                if (!open) return@launch
                state.showSession(session.id, if (request.openFilesAfterConnect) AppPage.FILES else AppPage.TERMINAL)
            } catch (e: Exception) {
                credentials?.clear()
                if (e is CancellationException) throw e
                if (!open) return@launch
                // Session limits and missing entries are reported by check()/error() with localized text.
                toast((e as? IllegalStateException)?.message ?: tr("无法读取凭据，请重新导入密钥或保存密码。"))
            }
        }
    }

    /** Asks for an unsaved password, or an encrypted key's passphrase, first. */
    fun begin(request: ConnectRequest) {
        val cardId = request.reuseSessionId ?: request.terminateSessionId
        if (cardId != null && sessionById(cardId)?.sourceConfirmed == false) {
            state.confirmSourceRequest = request
            return
        }
        if (request.host.missingPrivateKey) {
            toast(trf("请先在主机设置中恢复 %s 的登录目标并重新导入 SSH 私钥。", request.host.username + "@" + request.host.target().endpoint))
        } else if (request.host.needsTypedSecret(app.vault)) state.connectRequest = request
        else start(request)
    }

    fun confirmSource(request: ConnectRequest) {
        state.confirmSourceRequest = null
        val id = request.reuseSessionId ?: request.terminateSessionId ?: return
        if (service?.confirmSource(id, request.host) == true) begin(request)
    }

    fun connect(host: Host, mode: SessionMode, title: String = "", reuseSessionId: String? = null, openFilesAfterConnect: Boolean = false) {
        begin(ConnectRequest(host, mode, title, reuseSessionId, openFilesAfterConnect))
    }

    /** The secret [request] waited for was typed: goes on with what it was asked for. */
    fun continueWith(request: ConnectRequest, password: String, passphrase: String) {
        state.connectRequest = null
        when {
            request.plugins -> state.pluginTarget = PluginTarget(request.host, password, passphrase)
            request.desktop -> {
                startDesktop(request.host, password, passphrase, show = !request.desktopSmall)
                if (request.desktopSmall) state.pipDesktopHostId = request.host.id
            }
            request.voice -> {
                val targetSession = request.voiceSession
                val backend = request.voiceBackend
                if (targetSession != null && backend != null && sessionById(targetSession.id) === targetSession &&
                    request.voiceInputEpoch != null && targetSession.inputEpoch == request.voiceInputEpoch &&
                    targetSession.state.value.phase == Phase.CONNECTED && resolveVoiceBackend(targetSession) == backend) {
                    launchVoice(
                        session = targetSession,
                        originEpoch = request.voiceInputEpoch,
                        login = request.host,
                        mode = request.voiceMode ?: VoiceMode.LIVE,
                        route = request.voiceRoute ?: AudioRoute.SPEAKER,
                        backend = backend,
                        password = password,
                        passphrase = passphrase,
                    )
                } else toast(tr("终端连接已变更，请在当前终端重新拨号"))
            }
            else -> start(request, password, passphrase)
        }
    }

    /**
     * Ends a session and everything in it, without asking. A disconnected tmux session is killed over a fresh login;
     * see [SessionService.close] for the rest.
     */
    fun closeSession(session: TerminalConnection) {
        if (session.closeForgets(session.state.value.active)) begin(session.terminateRequest(savedHost(session.host)))
        else service?.close(session.id)
    }

    /**
     * Force delete: the card goes at once. Its tmux session is then ended over a fresh login with the saved credentials,
     * asking nothing, and one that could not be ended is reported.
     */
    fun forceDelete(session: TerminalConnection) {
        val bound = service ?: return
        if (session.state.value.active) return
        val login = savedHost(session.host)
        if (!session.sourceConfirmed || !login.logsInUnattended(app.vault)) {
            bound.forget(session.id)
            toast(trf("会话卡片已移除，但未能终止远端会话：%s", tr("没有已保存的登录信息")))
            return
        }
        scope.launch {
            val failure = try {
                val credentials = withContext(Dispatchers.IO) { app.vault.credentialsFor(login, "", "") }
                try { bound.forceDelete(session.id, credentials) } finally { credentials.clear() }
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                bound.forget(session.id)
                e.message ?: tr("无法读取凭据，请重新导入密钥或保存密码。")
            }
            failure?.let { toast(trf("会话卡片已移除，但未能终止远端会话：%s", it)) }
        }
    }

    /** tmux restarts the pane over the live connection; a plain shell gets a fresh one by reconnecting. */
    fun restartSession(session: TerminalConnection) {
        if (session.mode != SessionMode.TMUX) begin(session.reconnectRequest(savedHost(session.host)))
        else scope.launch { if (!session.restartPane()) toast(tr("未能重启会话，请检查连接后重试")) }
    }

    /** Gives up [session]'s tmux for a plain shell on the same host, under the same title. */
    fun switchToShell(session: TerminalConnection) {
        service?.close(session.id)
        service?.forget(session.id)
        connect(savedHost(session.host), SessionMode.SHELL, session.title.value)
    }

    /** A new session in [directory]; with [agent], that agent is started there and names the session. */
    fun launchOn(host: Host, directory: String, agent: AgentLaunch?) {
        if (!StartDirectory.isSupported(directory)) {
            toast(tr(StartDirectory.UNSUPPORTED_MESSAGE))
            return
        }
        begin(launchRequest(host, directory, agent))
    }

    /** Attaches a tmux session already on the server; one the app already holds opens its card instead. */
    fun attachOn(host: Host, name: String) {
        sessions.tmuxCard(host, name)?.let {
            state.showSession(it.id)
            return
        }
        begin(ConnectRequest(host, SessionMode.TMUX, attach = name))
    }

    /** Logs in to [host]'s desktop; the phone's screen in pixels and its density cap the desktop's encode size. */
    private fun startDesktop(host: Host, password: String = "", passphrase: String = "", show: Boolean = true) {
        val bound = readyService() ?: return
        val metrics = context.resources.displayMetrics
        val (width, height) = if (Build.VERSION.SDK_INT >= 30)
            context.getSystemService(WindowManager::class.java).maximumWindowMetrics.bounds.let { it.width() to it.height() }
        else metrics.widthPixels to metrics.heightPixels
        bound.openDesktop(host, password, passphrase, width, height, metrics.densityDpi)
        if (show) state.showDesktop(host.id)
    }

    /** The desktop button: straight in when it is already open, else log in (asking for an unsaved secret first). */
    fun openDesktop(host: Host) {
        val bound = readyService() ?: return
        val existing = bound.desktops.connections.value.desktopFor(host)
        if (existing != null && existing.active) {
            state.showDesktop(host.id)
            return
        }
        if (host.needsTypedSecret(app.vault)) state.connectRequest = ConnectRequest(host, SessionMode.SHELL, desktop = true)
        else startDesktop(host)
    }

    /** The dock's desktop button: the host's desktop in the small window over the terminal, or gone again. */
    fun toggleDesktopPip(host: Host) {
        val existing = desktopFor(host)
        if (state.pipDesktopHostId == host.id && existing != null) { state.pipDesktopHostId = null; return }
        if (existing == null || !existing.active) {
            // A secret to type is asked for first; the desktop then opens small all the same.
            if (host.needsTypedSecret(app.vault)) {
                state.connectRequest = ConnectRequest(host, SessionMode.SHELL, desktop = true, desktopSmall = true)
                return
            }
            startDesktop(host, show = false)
        }
        state.pipDesktopHostId = host.id
    }

    /**
     * [hostId]'s desktop. The registry itself is asked besides the collected map: right after the service binds again
     * (a rotation recreates the activity), the map still holds the empty value it had before.
     */
    fun desktopOf(hostId: String?): DesktopConnection? =
        hostId?.let { (service?.desktops?.connections?.value ?: openDesktops.value)[it] }

    fun desktopFor(host: Host): DesktopConnection? =
        (service?.desktops?.connections?.value ?: openDesktops.value).desktopFor(host)

    fun closeDesktop(host: Host) {
        val desktops = service?.desktops ?: return
        if (desktops.connections.value.desktopFor(host) != null) desktops.close(host.id)
    }

    fun closeDesktop(hostId: String) { service?.desktops?.close(hostId) }

    fun voiceOf(session: TerminalConnection): VoiceConnection? =
        (service?.voices?.connections?.value ?: openVoices.value)[session.host.id]?.takeIf { it.sessionId == session.id }

    /** A tap queued on a previous call must never send a control key to its replacement. */
    private fun currentVoice(voice: VoiceConnection?) = voice?.takeIf { service?.voices?.get(it.host.id) === it }

    fun closeVoice(hostId: String) { service?.stopVoice(hostId) }

    fun isBluetoothAudioAvailable(): Boolean = VoiceAudioEngine.isBluetoothAvailable(context)

    private fun sessionById(id: String): TerminalConnection? =
        service?.sessions?.value?.find { it.id == id }

    private fun resolveVoiceBackend(session: TerminalConnection): VoiceBackend =
        if (session.voiceAgent() == CodingAgent.CODEX) VoiceBackend.CODEX else VoiceBackend.AGY

    /** Starts an `agy` or `codex` voice session (asking for an unsaved SSH secret first if needed). */
    fun startVoice(session: TerminalConnection, mode: VoiceMode, route: AudioRoute) {
        val host = savedHost(session.host)
        val epoch = session.inputEpoch ?: return
        val backend = resolveVoiceBackend(session)
        if (host.needsTypedSecret(app.vault)) {
            state.connectRequest = ConnectRequest(
                host = host,
                mode = SessionMode.SHELL,
                voice = true,
                voiceSession = session,
                voiceInputEpoch = epoch,
                voiceMode = mode,
                voiceRoute = route,
                voiceBackend = backend,
            )
            return
        }
        launchVoice(session, epoch, host, mode, route, backend)
    }

    private fun launchVoice(
        session: TerminalConnection,
        originEpoch: Long,
        login: Host,
        mode: VoiceMode,
        route: AudioRoute,
        backend: VoiceBackend,
        password: String = "",
        passphrase: String = "",
    ) {
        val bound = readyService() ?: return
        val host = session.host.sessionLogin(login)
        val targetSessionId = session.id
        fun ownsTerminal() = bound.sessions.value.any { it === session } && session.inputEpoch == originEpoch
        if (!ownsTerminal()) return
        fun writeOwnerKey(key: String) = ownsTerminal() && session.writeAgyKey(key, originEpoch)
        val ownerTmux = session.remoteSessionName.takeIf { session.mode == SessionMode.TMUX }
        // End any other active agy /voice session cleanly (F7) before VoiceRegistry hands over audio.
        bound.voices.live.forEach { existing ->
            if (existing.backend == VoiceBackend.AGY && existing.startKeySent && existing.sessionId != targetSessionId) {
                existing.writeOwnerKey("\u001b[18~")
            }
        }
        bound.startVoice(host, targetSessionId, password, passphrase, mode, route, backend, ownerTmux,
            readCodexThread = {
                if (ownsTerminal()) session.readCodexThread(originEpoch) else null
            }) { _, _ ->
            if (!ownsTerminal() || session.state.value.phase != Phase.CONNECTED) {
                return@startVoice VoiceReadyOutcome.SESSION_GONE
            }
            if (backend == VoiceBackend.CODEX) {
                if (session.voiceAgent() != CodingAgent.CODEX) {
                    return@startVoice VoiceReadyOutcome.AGY_EXITED
                }
                // Codex voice bridges directly over app-server WebRTC — no terminal hotkeys or loopback port checks.
                return@startVoice VoiceReadyOutcome.INJECTED
            }
            if (writeOwnerKey("\u001b[17~")) VoiceReadyOutcome.INJECTED else VoiceReadyOutcome.AGY_EXITED
        }.writeOwnerKey = ::writeOwnerKey
    }

    fun toggleVoiceMute(shown: VoiceConnection?) {
        val voice = currentVoice(shown) ?: return
        val muted = voice.toggleMute() ?: return
        if (voice.backend == VoiceBackend.AGY) {
            // F6 pauses/resumes agy voice capture on the owning session only.
            voice.writeOwnerKey("\u001b[17~")
            toast(tr(if (muted) "已静音（F6）" else "已恢复麦克风"))
        } else {
            toast(tr(if (muted) "已静音" else "已恢复麦克风"))
        }
    }

    fun cycleVoiceRoute(shown: VoiceConnection?) {
        val voice = currentVoice(shown) ?: return
        val route = voice.cycleAudioRoute()
        val label = when (route) {
            AudioRoute.SPEAKER -> tr("已切换扬声器")
            AudioRoute.EARPIECE -> tr("已切换听筒")
            AudioRoute.BLUETOOTH -> tr("已切换蓝牙耳机")
        }
        toast(label)
    }

    fun hangupVoice(shown: VoiceConnection?) {
        val voice = currentVoice(shown) ?: return
        if (voice.backend == VoiceBackend.AGY && voice.startKeySent) {
            // F7 ends agy's active voice mode only if the start key was actually sent to the owning connected session.
            voice.writeOwnerKey("\u001b[18~")
        }
        service?.stopVoice(voice.host.id)
    }

    fun desktopSupported(host: Host): Boolean {
        val system = HostSystem.fromStored(host.os)
        val family = when {
            system.isLinux -> "linux-"
            system == HostSystem.MACOS -> "macos-"
            system == HostSystem.WINDOWS -> "windows-"
            else -> return false
        }
        return desktopTargets.any { it.startsWith(family) }
    }

    /** Whether [host] offers its desktop from a terminal: the plugin runs there and a desktop was found. */
    fun desktopReady(host: Host) = desktopSupported(host) && DesktopProbe.decode(host.desktop) == DesktopProbe.YES

    /** The desktop button of [host], as [DesktopButton.derive] tells it from the host's probe and its desktop's [phase]. */
    fun desktopButton(host: Host, online: Boolean, sessionConnected: Boolean, phase: DesktopPhase) = DesktopButton.derive(
        online, sessionConnected, HostSystem.fromStored(host.os).let { if (it.isLinux) "LINUX" else it.name },
        desktopSupported(host), DesktopProbe.decode(host.desktop), host.desktopProbedAt, System.currentTimeMillis(), phase)

    fun managePlugins(host: Host) {
        if (host.needsTypedSecret(app.vault)) state.connectRequest = ConnectRequest(host, host.newSessionMode, plugins = true)
        else state.pluginTarget = PluginTarget(host)
    }

    /** Open the SFTP browser: reuse a CONNECTED session for this host, else connect a SHELL session. */
    fun browseFiles(host: Host) {
        readyService() ?: return
        val existing = sessions.connectedTo(host)
        if (existing != null) {
            state.showSession(existing.id, AppPage.FILES)
            return
        }
        // Prefer a short-lived SHELL session so browsing does not create a remote tmux session.
        connect(host, SessionMode.SHELL, openFilesAfterConnect = true)
    }

    /** System share sheet → SFTP upload (+ Codex/Grok paste) on a connected session. */
    fun uploadSharedImages(session: TerminalConnection, uris: List<Uri>) {
        if (uris.isEmpty()) return
        state.showSession(session.id)
        if (!session.transfers.uploadSharedImages(context, session, uris))
            toast(tr("已有传输进行中，请稍后再试"))
    }

    /** Shared images go to the one connected session; with several, they wait for the user to pick one. */
    fun routeSharedImages(uris: List<Uri>, available: List<TerminalConnection>) {
        if (uris.isEmpty()) return
        val connected = available.filter { it.state.value.phase == Phase.CONNECTED }
        when {
            connected.isEmpty() -> {
                toast(tr("请先连接一台主机后再分享文件"))
                state.page = AppPage.HOME
            }
            connected.size == 1 -> uploadSharedImages(connected.first(), uris)
            else -> service?.pendingSharedImages?.let { it.value = it.value + uris }
        }
    }

    fun dismissSharedImages() { service?.pendingSharedImages?.value = emptyList() }
}
