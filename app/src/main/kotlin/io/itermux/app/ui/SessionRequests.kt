package io.itermux.app.ui

import io.itermux.app.data.Host
import io.itermux.app.data.hasSameLoginAs
import io.itermux.app.data.newSessionMode
import io.itermux.app.data.prefersMosh
import io.itermux.app.data.sessionLogin
import io.itermux.app.session.AgentLaunch
import io.itermux.app.session.SessionService
import io.itermux.app.session.StartDirectory
import io.itermux.app.session.TerminalConnection
import io.itermux.ssh.Credentials
import io.itermux.ssh.Phase
import io.itermux.ssh.SessionMode

/** A new session on [host] in [directory]; with [agent], that agent is started there and names the session. */
internal fun launchRequest(host: Host, directory: String, agent: AgentLaunch?) =
    if (agent != null) ConnectRequest(host, host.newSessionMode, agent.title, startupCommand = agent.commandLine,
        agentHooks = agent.reportsStatus, agent = agent.agent, launch = agent)
    else ConnectRequest(host, host.newSessionMode, startupCommand = StartDirectory.command(directory))

/** A fresh login on this card's host: a disconnected tmux session is ended on the server; see [SessionService.close]. */
internal fun TerminalConnection.terminateRequest(saved: Host = host) = ConnectRequest(host.sessionLogin(saved), SessionMode.SHELL, terminateSessionId = id)

/** Reconnects this card to its original SSH login, reusing a password saved since it opened. */
internal fun TerminalConnection.reconnectRequest(saved: Host = host) =
    ConnectRequest(host.sessionLogin(saved), mode, title.value, reuseSessionId = id)

/**
 * Opens the session [request] asks for: this card reconnected, or a new one. Then names it and queues its startup command.
 * The caller handles [ConnectRequest.terminateSessionId] requests itself.
 */
internal suspend fun SessionService.openFor(request: ConnectRequest, credentials: Credentials): TerminalConnection {
    val session = if (request.reuseSessionId != null) {
        reconnect(request.reuseSessionId, credentials)
    } else {
        // File browsing needs only SFTP, so it never starts a mosh server.
        open(request.host, request.mode, credentials, preferMosh = request.host.prefersMosh && !request.openFilesAfterConnect,
            attach = request.attach)
    }
    if (request.title.isNotBlank()) session.rename(request.title)
    request.agent?.let { session.launchedAgent.value = it }
    // Only now is the tmux session known that the agent's hooks report to.
    val activeMic = voices.activeMicEndpoint(request.host)
    val startup = request.launch?.commandLine(
        session = session.remoteSessionName.takeIf { session.mode == SessionMode.TMUX },
        antigravityMic = activeMic,
    ) ?: request.startupCommand
    startup?.let { session.runWhenConnected(it, request.agent.takeIf { request.agentHooks }) }
    return session
}

/** The card already attached to [host]'s tmux session [name], if any. */
internal fun List<TerminalConnection>.tmuxCard(host: Host, name: String) =
    firstOrNull { it.sourceConfirmed && it.host.hasSameLoginAs(host) && it.mode == SessionMode.TMUX && it.remoteSessionName == name }

/** The tmux sessions of [host] that already have a card, which the launch sheet marks as open. */
internal fun List<TerminalConnection>.openTmuxNames(host: Host) =
    filter { it.sourceConfirmed && it.host.hasSameLoginAs(host) && it.mode == SessionMode.TMUX }.map { it.remoteSessionName }.toSet()

/** A connected session on [host] whose SFTP the file browser can reuse. */
internal fun List<TerminalConnection>.connectedTo(host: Host) =
    firstOrNull { it.host.hasSameLoginAs(host) && it.state.value.phase == Phase.CONNECTED }
