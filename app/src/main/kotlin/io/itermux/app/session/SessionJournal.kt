package io.itermux.app.session

import android.annotation.SuppressLint
import android.content.Context
import androidx.core.content.edit
import io.itermux.app.data.Host
import io.itermux.ssh.AuthMethod
import io.itermux.ssh.Target
import io.itermux.ssh.SessionMode
import io.itermux.ssh.Tmux
import org.json.JSONArray
import org.json.JSONObject

/** Saves the SSH destination of each terminal card, without storing credentials, output or input. */
internal class SessionJournal(context: Context) {
    private val preferences = context.getSharedPreferences("session-journal", Context.MODE_PRIVATE)
    data class Entry(
        val id: String,
        val hostId: String,
        val mode: SessionMode,
        val title: String,
        /** Remote tmux session name; legacy entries without the field keep [Tmux.LEGACY_SESSION]. */
        val remoteSessionName: String = Tmux.LEGACY_SESSION,
        val sessionNumber: Int = 0,
        /** A tmux session that was already on the server, which the app attached to and never ends. */
        val external: Boolean = false,
        /** What its agent reported last, for the session list to show until the host answers again. */
        val agentStatus: AgentStatus? = null,
        /** The name the user gave the card; blank for the derived one. */
        val name: String = "",
        val source: Target? = null,
        val sourceConfirmed: Boolean = false,
    ) {
        fun restoreHost(saved: Host): Host {
            val target = source ?: return saved
            if (saved.target(mode) == target) return saved
            // The saved row now belongs to a different login. Only the original address and account belong on this card.
            return Host(id = hostId, name = target.address, address = target.address, port = target.port,
                username = target.username, auth = target.auth.name, mode = mode.name)
        }
    }

    fun read(): List<Entry> = runCatching {
        val array = JSONArray(preferences.getString("sessions", "[]"))
        (0 until array.length()).mapNotNull { index ->
            runCatching {
                val item = array.getJSONObject(index)
                val remote = item.optString("remoteSessionName").ifBlank { Tmux.LEGACY_SESSION }
                val mode = SessionMode.valueOf(item.getString("mode"))
                val source = decodeSource(item, mode)
                Entry(
                    item.getString("id"),
                    item.getString("hostId"),
                    mode,
                    clipSessionTitle(shortenLegacyAgentTitle(item.optString("title"))),
                    Tmux.sanitizeSessionName(remote),
                    item.optInt("sessionNumber", 0).coerceAtLeast(0),
                    item.optBoolean("external", false),
                    item.optJSONObject("agentStatus")?.let(::decodeAgentStatus),
                    sessionName(item.optString("name")),
                    source,
                    source != null && item.opt("sourceConfirmed") == true
                )
            }.getOrNull()
        }.distinctBy { it.id }.let { entries ->
            // Keeps list order while capping each host at the live per-host limit.
            val perHost = HashMap<String, Int>()
            entries.filter { perHost.merge(it.hostId, 1, Int::plus)!! <= SessionService.MAX_SESSIONS_PER_HOST }
        }
    }.getOrDefault(emptyList())

    /** On first upgrade an edit may arrive before the service has rewritten the old journal. */
    @SuppressLint("UseKtx") // The KTX edit helper discards commit()'s success flag.
    fun rememberSourceBeforeEdit(host: Host) = synchronized(writeLock) {
        val items = runCatching { JSONArray(preferences.getString("sessions", "[]")) }.getOrNull() ?: return@synchronized
        var changed = false
        for (i in 0 until items.length()) {
            val item = items.optJSONObject(i) ?: continue
            if (item.optString("hostId") == host.id && decodeSource(item, SessionMode.SHELL) == null) {
                item.put("source", encodeSource(host)).put("sourceConfirmed", false)
                changed = true
            }
        }
        // Persist the source before Room replaces these credentials, even if the process dies during the edit.
        if (changed) check(preferences.edit().putString("sessions", items.toString()).commit())
    }

    private companion object {
        val writeLock = Any()
        fun decodeSource(item: JSONObject, mode: SessionMode): Target? = runCatching {
            val source = item.optJSONObject("source") ?: return null
            val address = source.opt("address") as? String ?: return null
            val port = source.opt("port") as? Int ?: return null
            val username = source.opt("username") as? String ?: return null
            val auth = source.opt("auth") as? String ?: return null
            Target(address, port, username, AuthMethod.valueOf(auth), mode)
        }.getOrNull()

        fun encodeSource(host: Host) = JSONObject()
            .put("address", host.address).put("port", host.port).put("username", host.username).put("auth", host.auth)
    }

    fun save(sessions: List<TerminalConnection>) = synchronized(writeLock) {
        val array = JSONArray()
        sessions.forEach { session ->
            array.put(
                JSONObject()
                    .put("id", session.id)
                    .put("hostId", session.host.id)
                    .put("mode", session.mode.name)
                    .put("title", session.title.value)
                    .put("source", encodeSource(session.host))
                    .put("sourceConfirmed", session.sourceConfirmed)
                    .put("remoteSessionName", session.remoteSessionName)
                    .put("sessionNumber", session.sessionNumber)
                    .put("external", session.external)
                    .put("agentStatus", session.lastAgentStatus.value?.let(::encodeAgentStatus))
                    .put("name", session.name.value)
            )
        }
        // apply updates memory immediately and Android flushes pending writes at lifecycle boundaries.
        preferences.edit { putString("sessions", array.toString()) }
    }
}

private fun encodeAgentStatus(status: AgentStatus) = JSONObject()
    .put("state", status.state.name).put("agent", status.agent).put("tool", status.tool).put("detail", status.detail)
    .put("task", status.task).put("elapsedMillis", status.elapsedMillis).put("directory", status.directory)
    .put("workedSeconds", status.workedSeconds).put("reply", status.reply)

private fun decodeAgentStatus(item: JSONObject): AgentStatus? = runCatching {
    AgentStatus(AgentStatus.State.valueOf(item.getString("state")), item.optString("agent"), item.optString("tool"),
        item.optString("detail"), item.optString("task"), item.optLong("elapsedMillis"), item.optString("directory"),
        if (item.has("workedSeconds")) item.getLong("workedSeconds") else null, item.optString("reply"))
}.getOrNull()

/** Agent sessions used to be titled "Claude Code · folder"; they now carry the short agent name. */
internal fun shortenLegacyAgentTitle(title: String): String =
    if (title.startsWith("Claude Code · ")) "Claude" + title.removePrefix("Claude Code") else title
