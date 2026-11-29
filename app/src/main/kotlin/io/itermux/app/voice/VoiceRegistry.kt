package io.itermux.app.voice

import io.itermux.app.ItermuxApp
import io.itermux.app.data.Host
import io.itermux.app.data.hasSameLoginAs
import io.itermux.desktop.AudioRoute
import io.itermux.desktop.VoiceBackend
import io.itermux.desktop.VoiceCallPhase
import io.itermux.desktop.VoiceMode
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.update
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/** One-shot failure notification emitted even when a failed [VoiceConnection] is immediately cleaned up. */
internal data class VoiceFailure(val hostId: String, val sessionId: String, val message: String)

/** Non-error status notification (e.g. remote `agy` hang_up or no-stream hint) surfaced to the UI. */
internal data class VoiceNotice(val hostId: String, val sessionId: String, val message: String)

/**
 * Holds the active `roamtty-desktop voice` session in [io.itermux.app.session.SessionService],
 * keyed by host id while enforcing at most one live voice call across the entire app so Android's
 * communication audio route and microphone never overlap between sessions or hosts.
 */
internal class VoiceRegistry private constructor(
    private val scope: CoroutineScope,
    private val tmuxSessionsForHost: (Host) -> List<String>,
    private val onChange: () -> Unit,
    private val fullConnectionFactory: (
        host: Host,
        sessionId: String,
        password: String,
        passphrase: String,
        tmuxSessions: () -> List<String>,
        onReady: (VoiceMode, Int) -> VoiceReadyOutcome,
        onEnded: (VoiceConnection) -> Unit,
        onNotice: (String) -> Unit,
        isCurrentOwner: () -> Boolean,
        backend: VoiceBackend,
        ownerTmuxSession: String?,
    ) -> VoiceConnection,
) {
    constructor(
        scope: CoroutineScope,
        tmuxSessionsForHost: (Host) -> List<String>,
        onChange: () -> Unit,
        connectionFactory: (
            host: Host,
            sessionId: String,
            password: String,
            passphrase: String,
            tmuxSessions: () -> List<String>,
            onReady: (VoiceMode, Int) -> VoiceReadyOutcome,
            onEnded: (VoiceConnection) -> Unit,
            onNotice: (String) -> Unit,
            isCurrentOwner: () -> Boolean,
        ) -> VoiceConnection,
    ) : this(
        scope = scope,
        tmuxSessionsForHost = tmuxSessionsForHost,
        onChange = onChange,
        fullConnectionFactory = { host, sessionId, password, passphrase, tmuxSessions, onReady, onEnded, onNotice, isCurrentOwner, _, _ ->
            connectionFactory(host, sessionId, password, passphrase, tmuxSessions, onReady, onEnded, onNotice, isCurrentOwner)
        },
    )

    constructor(
        app: ItermuxApp,
        scope: CoroutineScope,
        tmuxSessionsForHost: (Host) -> List<String>,
        onChange: () -> Unit,
    ) : this(
        scope = scope,
        tmuxSessionsForHost = tmuxSessionsForHost,
        onChange = onChange,
        fullConnectionFactory = { host, sessionId, password, passphrase, tmuxSessions, onReady, onEnded, onNotice, isCurrentOwner, backend, ownerTmuxSession ->
            VoiceConnection(
                host = host,
                sessionId = sessionId,
                app = app,
                scope = scope,
                password = password,
                passphrase = passphrase,
                tmuxSessions = tmuxSessions,
                onReady = onReady,
                onEnded = onEnded,
                onNotice = onNotice,
                isCurrentOwner = isCurrentOwner,
                backend = backend,
                ownerTmuxSession = ownerTmuxSession,
            )
        },
    )

    private val mutable = MutableStateFlow<Map<String, VoiceConnection>>(emptyMap())
    val connections: StateFlow<Map<String, VoiceConnection>> = mutable.asStateFlow()

    private val mutableFailures = MutableSharedFlow<VoiceFailure>(extraBufferCapacity = 8)
    val failures: SharedFlow<VoiceFailure> = mutableFailures.asSharedFlow()

    private val mutableNotices = MutableSharedFlow<VoiceNotice>(extraBufferCapacity = 8)
    val notices: SharedFlow<VoiceNotice> = mutableNotices.asSharedFlow()

    /** Monotonic per-host generation so a superseded connection's async `VoiceEnvironment.clear()` never clobbers a new call. */
    private val hostGenerations = ConcurrentHashMap<Pair<String, String>, AtomicLong>()

    operator fun get(hostId: String): VoiceConnection? = mutable.value[hostId]

    /** Active `ANTIGRAVITY_MIC` endpoint (`127.0.0.1:<port>`) for [host], or null when idle or running Codex voice. */
    fun activeMicEndpoint(host: Host): String? =
        mutable.value[host.id]?.takeIf { it.host.hasSameLoginAs(host) }
            ?.takeIf { it.active && it.backend == VoiceBackend.AGY }
            ?.micPort
            ?.takeIf { it > 0 }
            ?.let(VoiceEnvironment::endpoint)

    val live: List<VoiceConnection> get() = mutable.value.values.filter { it.active }

    fun start(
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
        val account = host.target().endpoint to host.username
        val generation = hostGenerations.computeIfAbsent(account) { AtomicLong(0L) }
        val gen = generation.incrementAndGet()
        val connection = fullConnectionFactory(
            host,
            sessionId,
            password,
            passphrase,
            { tmuxSessionsForHost(host) },
            onReady,
            ::onEnded,
            { msg ->
                if (msg.isNotBlank()) {
                    mutableNotices.tryEmit(VoiceNotice(host.id, sessionId, msg))
                }
            },
            { generation.get() == gen },
            backend,
            ownerTmuxSession,
        )
        // Android only has one communication audio route & mic: supersede every active voice call across all hosts.
        val superseded = mutable.getAndUpdate { mapOf(host.id to connection) }.values.toList()
        superseded.forEach { prev ->
            prev.clearSecrets()
            prev.hangup()
        }
        connection.start(mode, route, readCodexThread)
        onChange()
        return connection
    }

    private fun onEnded(connection: VoiceConnection) {
        val failed = connection.ui.value.phase as? VoiceCallPhase.Failed
        var removed = false
        mutable.update { current ->
            removed = false
            if (current[connection.host.id] !== connection || connection.active) {
                current
            } else {
                removed = true
                current - connection.host.id
            }
        }
        if (failed != null) {
            mutableFailures.tryEmit(VoiceFailure(connection.host.id, connection.sessionId, failed.message))
        }
        if (removed) {
            connection.release()
        }
        onChange()
    }

    fun close(hostId: String) {
        var removed: VoiceConnection? = null
        mutable.update { current ->
            removed = current[hostId]
            if (removed == null) current else current - hostId
        }
        val c = removed ?: return
        c.clearSecrets()
        c.hangup()
        onChange()
    }

    /** Stops any voice connection owned by terminal session [sessionId]. */
    fun closeBySession(sessionId: String) {
        val toClose = mutableListOf<VoiceConnection>()
        mutable.update { current ->
            toClose.clear()
            val remaining = current.filterValues { conn ->
                if (conn.sessionId == sessionId) {
                    toClose += conn
                    false
                } else {
                    true
                }
            }
            if (toClose.isEmpty()) current else remaining
        }
        if (toClose.isEmpty()) return
        toClose.forEach {
            it.clearSecrets()
            it.hangup()
        }
        onChange()
    }

    fun networkChanged() = mutable.value.values.forEach { it.networkChanged() }

    fun networkLost() = mutable.value.values.forEach { it.networkLost() }

    /** Hangs up all active voice calls without blocking the caller (Main) thread on audio teardown. */
    fun closeAll() {
        val all = mutable.getAndUpdate { emptyMap() }.values.toList()
        all.forEach {
            it.clearSecrets()
            it.hangup()
        }
        onChange()
    }
}
