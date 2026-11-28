package io.itermux.app.session

import io.itermux.ssh.TmuxSessionInfo
import java.security.MessageDigest

/**
 * What an AI agent in a tmux session reports through the hooks [AgentHooks] adds: its state, the tool it is running and
 * the task (the last prompt), and the folder the pane is in. Read with [Tmux.agentStatusCommand]; see [parse].
 */
data class AgentStatus(
    val state: State,
    val agent: String,
    val tool: String,
    val detail: String,
    val task: String,
    /** Elapsed milliseconds the state has lasted, on the host's clock. */
    val elapsedMillis: Long,
    /** The pane's working directory; empty when tmux did not say. */
    val directory: String = "",
    /** Seconds the last turn worked, once it stopped; null while one runs, or before the first. */
    val workedSeconds: Long? = null,
    /** The start of the agent's last answer, on one line; empty while a turn runs, or when it gave none. */
    val reply: String = "",
) {
    enum class State { WORKING, WAITING, IDLE }

    companion object {
        private val shells = setOf("bash", "zsh", "fish", "dash", "ash", "ksh", "csh", "tcsh", "nu", "pwsh", "login")

        /**
         * Agents that run under their `/bin/sh` launcher, which ends the report itself ([AgentHooks]): the pane shows the
         * launcher's shell while they run, "sh" on Linux but "bash" on macOS, whose `/bin/sh` is bash.
         */
        private val launched = setOf("codex", "grok", "agy")

        /**
         * Output of the status command: `pane_command|state|since|agent|tool|detail|worked|task|reply` (`worked` and
         * `reply` missing in older reports), the pane's path, then the
         * host's time. The state counts only while the pane still runs a program: an agent killed before it could report
         * leaves its last state behind, but the pane is back at a shell.
         */
        fun parse(output: String?): AgentStatus? {
            val lines = output?.lines()?.filter { it.isNotBlank() } ?: return null
            val fields = lines.firstOrNull()?.split('|', limit = 9)?.takeIf { it.size >= 7 } ?: return null
            val worked = if (fields.size >= 8) fields[6].trim().toLongOrNull() else null
            val task = if (fields.size >= 8) fields[7] else fields[6]
            val reply = if (fields.size == 9) clean(fields[8]) else ""
            if (isShell(fields[0]) && fields[3] !in launched) return null
            val state = when (fields[1]) {
                "working" -> State.WORKING
                "waiting" -> State.WAITING
                "idle" -> State.IDLE
                else -> return null
            }
            val since = fields[2].toLongOrNull()
            val now = lines.drop(1).lastOrNull()?.trim()?.toLongOrNull()
            val directory = directory(output)
            val elapsed = if (since != null && now != null) ((now - since) * 1000).coerceAtLeast(0) else 0
            return AgentStatus(state, fields[3], fields[4].trim(), fields[5].trim(), clean(task), elapsed, directory,
                worked.takeIf { state == State.IDLE }, reply.takeIf { state == State.IDLE }.orEmpty())
        }

        /** The shells a pane rests at; a report left under one is stale, and nothing else runs there. */
        internal fun isShell(command: String) = command.trimStart('-') in shells

        /** The folder the pane is in, from the same poll [parse] reads; known with or without an agent, empty when not. */
        fun directory(output: String?): String {
            val lines = output?.lines()?.filter { it.isNotBlank() } ?: return ""
            return if (lines.size >= 3) lines[1].trim() else ""
        }

        /** A byte-limited hook value may end in half a character. */
        private fun clean(value: String) = value.trim().trimEnd('�')
    }
}

/** What an agent reports from a listed tmux session, as [AgentStatus.parse] reads it; null without one. */
val TmuxSessionInfo.agent: AgentStatus?
    get() = AgentStatus.parse("$command|$agentReport" + (if (directory.isEmpty()) "" else "\n$directory") + "\n0")

/** Whether Antigravity CLI (`agy`) is currently active in a terminal session. */
internal fun isAgyActive(
    agentStatus: AgentStatus?,
    launchedAgent: CodingAgent?,
    agentPolled: Boolean,
    screenApp: ScreenApp,
): Boolean = CodingAgent.fromCommand(agentStatus?.agent) == CodingAgent.AGY ||
    (launchedAgent == CodingAgent.AGY && !agentPolled) ||
    screenApp == ScreenApp.AGY

/** Which voice-capable agent (`AGY` or `CODEX`) is currently active in a terminal session, or null. */
internal fun voiceAgentFor(
    agentStatus: AgentStatus?,
    launchedAgent: CodingAgent?,
    agentPolled: Boolean,
    screenApp: ScreenApp,
): CodingAgent? {
    if (isAgyActive(agentStatus, launchedAgent, agentPolled, screenApp)) return CodingAgent.AGY
    val codexActive = CodingAgent.fromCommand(agentStatus?.agent) == CodingAgent.CODEX ||
        (launchedAgent == CodingAgent.CODEX && !agentPolled) ||
        screenApp == ScreenApp.CODEX
    return if (codexActive) CodingAgent.CODEX else null
}

/** Whether a listed tmux session's pane is only at a shell prompt. */
val TmuxSessionInfo.idleShell: Boolean get() = agent == null && (command.isEmpty() || AgentStatus.isShell(command))

/**
 * An agent's [AgentStatus.reply] as the session list shows it: the Markdown it answers in read as plain text (no
 * emphasis, code ticks, heading marks, a leading list mark, links as their text), on one line.
 */
fun replyPreview(reply: String): String = reply
    .replace(MARKDOWN_LINK, "$1")
    .replace(MARKDOWN_EMPHASIS, "")
    .replace(MARKDOWN_HEADING, "$1")
    // The hook joins the lines, so only the first line's list or quote mark is known for one; a dash further on may be text.
    .replace(MARKDOWN_LEADING_MARK, "")
    .replace(WHITESPACE_RUN, " ")
    .trim()

// Compiled once: the session list reads every row's preview on each recomposition.
private val MARKDOWN_LINK = Regex("""\[([^\]]+)]\([^)]*\)""")
private val MARKDOWN_EMPHASIS = Regex("""\*\*|`+""")
private val MARKDOWN_HEADING = Regex("""(^|\s)#{1,6}\s+""")
private val MARKDOWN_LEADING_MARK = Regex("""^\s*([-*+>]|\d+\.)\s+""")
internal val WHITESPACE_RUN = Regex("""\s+""")

/** The tools agents run shell commands with. */
private val shellTools = setOf("Bash", "PowerShell", "run_terminal_command", "run_command", "shell", "exec_command", "local_shell")

/**
 * What the agent is running, for the session list: a shell command as `Running command`, as Claude Code says it, another tool by its name and what it
 * works on; empty while it runs nothing.
 */
fun agentActivity(status: AgentStatus?): String {
    if (status == null || status.state == AgentStatus.State.IDLE) return ""
    return when {
        status.detail.isEmpty() -> status.tool
        status.tool.isEmpty() -> status.detail
        status.tool in shellTools -> "Running ${status.detail}"
        else -> "${status.tool} ${status.detail}"
    }
}

/**
 * A session's name in the session list: the task its agent was given, else the agent's name and the name of the folder
 * it works in ("Claude · roamtty", the home as `~`), else [title] (one saved as "Claude Code · roamtty" shortened to
 * "Claude · roamtty"). Without a known agent the folder stands alone. Empty when there is none of these. The whole
 * folder is [sessionListPath].
 */
fun sessionListTitle(title: String, status: AgentStatus?, agent: CodingAgent?, username: String): String {
    status?.task?.takeIf { it.isNotBlank() }?.let { return it }
    sessionListPath(status, username).takeIf { it.isNotEmpty() }?.let { path ->
        val folder = if (path == "~" || path == "/") path else path.trimEnd('/').substringAfterLast('/')
        return if (agent == null) folder else "${agent.shortLabel} · $folder"
    }
    if (agent == null) return title
    return title.removePrefix("${agent.label} · ").takeIf { it != title }?.let { "${agent.shortLabel} · $it" } ?: title
}

/** The folder the session's agent works in, the home as `~`; empty when tmux did not say. */
fun sessionListPath(status: AgentStatus?, username: String): String = sessionListPath(status?.directory.orEmpty(), username)

/** [directory] as the session list shows it, the home as `~`; empty for none. */
fun sessionListPath(directory: String, username: String): String =
    directory.takeIf { it.isNotBlank() }?.let { homeRelative(it, username) } ?: ""

private fun homeRelative(path: String, username: String): String {
    val homes = if (username == "root") listOf("/root") else listOf("/home/$username", "/Users/$username")
    val home = homes.firstOrNull { path == it || path.startsWith("$it/") } ?: return path
    return "~" + path.removePrefix(home)
}

/**
 * Hooks of the coding agents that report to [AgentStatus] through a script kept on the host. Claude Code reads its hooks
 * from `--settings`; Codex and Grok start through a launcher in the same folder that adds theirs.
 */
object AgentHooks {
    /** Where the script and the agents' hook files live on the host; the shell expands the home. */
    const val SCRIPT_PATH = "~/.roamtty/agent-hook.sh"
    const val SETTINGS_PATH = "~/.roamtty/claude-hooks.json"

    val script: String by lazy {
        checkNotNull(AgentHooks::class.java.getResourceAsStream("/io/itermux/app/agent-hook.sh")) { "agent-hook.sh missing" }
            .use { it.readBytes().toString(Charsets.UTF_8) }
    }

    /**
     * The hook file [agent] needs on the host, as a name in `~/.roamtty` and its contents; true when it must run.
     * With [session], Claude Code's file names the tmux session it reports to.
     * With [antigravityMic], Antigravity CLI's launcher exports `ANTIGRAVITY_MIC` for voice audio forwarding.
     */
    fun hostFile(agent: CodingAgent, session: String? = null, antigravityMic: String? = null): Triple<String, String, Boolean> = when (agent) {
        CodingAgent.CLAUDE -> reportingSession(session)?.let { Triple("$SETTINGS_PREFIX$it.json", claudeSettings(it), false) }
            ?: Triple(SETTINGS_PATH.substringAfterLast('/'), claudeSettings, false)
        CodingAgent.CODEX -> Triple("codex", codexLauncher, true)
        CodingAgent.GROK -> Triple("grok", grokLauncher, true)
        CodingAgent.AGY -> Triple("agy", agyLauncher(antigravityMic), true)
    }

    /** What [agent] is typed as: Claude Code with its settings, the others through their launcher. */
    fun command(agent: CodingAgent): String = when (agent) {
        CodingAgent.CLAUDE -> agent.command
        else -> "~/.roamtty/${hostFile(agent).first}"
    }

    /** Where Claude Code started for tmux session [session] reads its hooks. */
    fun settingsPath(session: String?): String =
        reportingSession(session)?.let { "~/.roamtty/$SETTINGS_PREFIX$it.json" } ?: SETTINGS_PATH

    private const val SETTINGS_PREFIX = "claude-hooks-"

    /** [session] when it can go into a hook command and a file name as it is; anything else reports as before. */
    private fun reportingSession(session: String?): String? =
        session?.takeIf { it.length in 1..64 && it.all { c -> c in 'a'..'z' || c in 'A'..'Z' || c in '0'..'9' || c == '-' || c == '_' } }

    /**
     * Removes the settings of tmux sessions that ended long ago. A file stays while its session lives, and for a month
     * after: a background job outlives its pane, and restarting one fails without its settings.
     */
    val pruneSettings: String = "/bin/sh -c " + shellQuote(
        "PATH=\"\$PATH:/opt/homebrew/bin:/usr/local/bin:/opt/local/bin:/home/linuxbrew/.linuxbrew/bin:/snap/bin\"; export PATH; " +
            "find \"\$HOME/.roamtty\" -maxdepth 1 -name '$SETTINGS_PREFIX*.json' -mtime +30 2>/dev/null | while IFS= read -r file; do " +
            "name=\${file##*/$SETTINGS_PREFIX}; tmux has-session -t \"=\${name%.json}\" 2>/dev/null || rm -f \"\$file\"; done; exit 0")

    private fun hookCommand(agent: CodingAgent, action: String, session: String? = null) =
        "sh $SCRIPT_PATH ${agent.command} $action" + (session?.let { " $it" } ?: "")

    /** Contents of [SETTINGS_PATH], for Claude Code's `--settings`: merged with the user's own settings and hooks. */
    val claudeSettings: String by lazy { claudeSettings(null) }

    /**
     * As [claudeSettings], for an agent started in tmux session [session]. Background jobs inherit `--settings`, which
     * is all that tells them the session they belong to: they run outside tmux.
     */
    fun claudeSettings(session: String?): String {
        fun hook(event: String, action: String) =
            "\"$event\":[{\"hooks\":[{\"type\":\"command\",\"command\":\"${hookCommand(CodingAgent.CLAUDE, action, session)}\"}]}]"
        val hooks = listOf("SessionStart" to "start", "UserPromptSubmit" to "prompt", "PreToolUse" to "tool",
            "PostToolUse" to "post", "Notification" to "notify", "Stop" to "stop", "StopFailure" to "stop", "SessionEnd" to "end")
            .joinToString(",") { (event, action) -> hook(event, action) }
        val statusLine = "\"statusLine\":{\"type\":\"command\",\"command\":\"${hookCommand(CodingAgent.CLAUDE, "statusline")}\"}"
        return "{\"hooks\":{$hooks},$statusLine}"
    }

    /** Codex events, their key in Codex's hook state, and what the script makes of them. */
    private val codexEvents = listOf(
        Triple("SessionStart", "session_start", "start"), Triple("UserPromptSubmit", "user_prompt_submit", "prompt"),
        Triple("PreToolUse", "pre_tool_use", "tool"), Triple("PermissionRequest", "permission_request", "ask"),
        Triple("PostToolUse", "post_tool_use", "post"), Triple("Stop", "stop", "stop"),
        Triple("Interrupt", "interrupt", "stop"), Triple("SessionEnd", "session_end", "end"))

    /** Seconds a Codex hook may take; within Codex's limit for SessionEnd and Interrupt hooks, so it hashes as written. */
    private const val CODEX_TIMEOUT = 3

    /**
     * The hash Codex trusts a hook by: SHA-256 of its normalized definition as sorted, compact JSON (codex-rs hooks
     * `hook_hash`). Codex runs a session's hooks only once trusted, a trust it keeps in its config.toml.
     */
    internal fun codexHookHash(eventKey: String, command: String): String {
        val json = "{\"event_name\":\"$eventKey\",\"hooks\":[{\"async\":false,\"command\":\"$command\"," +
            "\"timeout\":$CODEX_TIMEOUT,\"type\":\"command\"}]}"
        val digest = MessageDigest.getInstance("SHA-256").digest(json.toByteArray(Charsets.UTF_8))
        return "sha256:" + digest.joinToString("") { "%02x".format(it) }
    }

    /**
     * `~/.roamtty/codex`: merges Roamtty's hooks into `${CODEX_HOME:-$HOME/.codex}/hooks.json` (preserving any user
     * hooks), records their canonical-path trust hash in `config.toml`, then launches `codex` with zero `-c` overrides
     * so Codex stays attached to its shared `app-server` daemon (required for full-duplex voice).
     */
    val codexLauncher: String by lazy {
        val specs = codexEvents.joinToString(",\n") { (event, key, action) ->
            "    (\"$event\", \"$key\", \"${hookCommand(CodingAgent.CODEX, action)}\")"
        }
        val fallbackHooks = codexEvents.joinToString(",") { (event, _, action) ->
            "\"$event\":[{\"hooks\":[{\"type\":\"command\",\"command\":\"${hookCommand(CodingAgent.CODEX, action)}\",\"timeout\":$CODEX_TIMEOUT}]}]"
        }
        val trust = codexEvents.map { (_, key, action) ->
            "trust $key ${codexHookHash(key, hookCommand(CodingAgent.CODEX, action))} \"\$(idx_of $key)\""
        }
        (listOf(
            "#!/bin/sh",
            "# Roamtty: starts Codex with hooks in hooks.json (no -c overrides so Codex stays attached to its shared app-server daemon).",
            "PATH=\"\$PATH:/opt/homebrew/bin:/usr/local/bin:/opt/local/bin:/home/linuxbrew/.linuxbrew/bin:/snap/bin\"; export PATH",
            "codex_home=\"\${CODEX_HOME:-\$HOME/.codex}\"",
            "mkdir -p \"\$codex_home\"",
            "real_home=\$(cd \"\$codex_home\" 2>/dev/null && pwd -P || printf '%s' \"\$codex_home\")",
            "hooks_file=\"\$real_home/hooks.json\"",
            "config=\"\$real_home/config.toml\"",
            "trust() {",
            "  header=\"[hooks.state.\\\"\$hooks_file:\$1:\${3:-0}:0\\\"]\"",
            "  grep -qF \"\$header\" \"\$config\" 2>/dev/null || printf '\\n%s\\ntrusted_hash = \"%s\"\\n' \"\$header\" \"\$2\" >> \"\$config\"",
            "}",
            "if command -v python3 >/dev/null 2>&1; then",
            "  idxs=\$(python3 - \"\$hooks_file\" <<'__ROAMTTY_CODEX_HOOKS__'",
            "import json, os, sys",
            "path = sys.argv[1]",
            "try:",
            "    with open(path, encoding=\"utf-8\") as f:",
            "        data = json.load(f)",
            "    if not isinstance(data, dict):",
            "        data = {}",
            "except Exception:",
            "    data = {}",
            "hooks = data.get(\"hooks\")",
            "if not isinstance(hooks, dict):",
            "    hooks = {}",
            "    data[\"hooks\"] = hooks",
            "specs = [",
            specs,
            "]",
            "changed = False",
            "for ev, key, cmd in specs:",
            "    groups = hooks.get(ev)",
            "    if not isinstance(groups, list):",
            "        groups = []",
            "        hooks[ev] = groups",
            "        changed = True",
            "    found = None",
            "    for i, g in enumerate(groups):",
            "        if isinstance(g, dict) and g.get(\"matcher\") is None and isinstance(g.get(\"hooks\"), list) and len(g[\"hooks\"]) == 1:",
            "            h = g[\"hooks\"][0]",
            "            if isinstance(h, dict) and h.get(\"type\") == \"command\" and h.get(\"command\") == cmd and h.get(\"timeout\") == $CODEX_TIMEOUT and not h.get(\"async\", False):",
            "                found = i",
            "                break",
            "    if found is None:",
            "        found = len(groups)",
            "        groups.append({\"hooks\": [{\"type\": \"command\", \"command\": cmd, \"timeout\": $CODEX_TIMEOUT}]})",
            "        changed = True",
            "    print(f\"{key}={found}\")",
            "if changed or not os.path.exists(path):",
            "    tmp = f\"{path}.{os.getpid()}.tmp\"",
            "    with open(tmp, \"w\", encoding=\"utf-8\") as f:",
            "        json.dump(data, f, indent=2)",
            "        f.write(\"\\n\")",
            "    os.replace(tmp, path)",
            "__ROAMTTY_CODEX_HOOKS__",
            "  )",
            "  idx_of() { printf '%s\\n' \"\$idxs\" | sed -n \"s/^\$1=//p\" | head -n 1; }",
            "elif [ ! -s \"\$hooks_file\" ]; then",
            "  printf '%s\\n' '{\"hooks\":{$fallbackHooks}}' > \"\$hooks_file\"",
            "  idx_of() { printf '0'; }",
            "else",
            "  idx_of() { printf '0'; }",
            "fi",
        ) + trust + listOf(
            "export ROAMTTY_AGENT=codex",
            "if [ -n \"\$TMUX_PANE\" ]; then",
            "  tmux set-option -q -t \"\$TMUX_PANE\" @roamtty_codex_cwd \"\$(pwd -P)\" 2>/dev/null",
            "  tmux set-option -q -t \"\$TMUX_PANE\" @roamtty_codex_start \"\$(date +%s)\" 2>/dev/null",
            "fi",
            "${hookCommand(CodingAgent.CODEX, "start")} </dev/null",
            "codex \"\$@\"",
        ) + launcherEnd(CodingAgent.CODEX)).joinToString("\n", postfix = "\n")
    }

    /** A launcher ends the report however its agent ended, as the agent's own end hook would, and exits as the agent did. */
    private fun launcherEnd(agent: CodingAgent) = listOf("status=\$?", "${hookCommand(agent, "end")} </dev/null", "exit \$status")

    /** Grok events and what the script makes of them. */
    private val grokEvents = listOf("SessionStart" to "start", "UserPromptSubmit" to "prompt", "PreToolUse" to "tool",
        "PostToolUse" to "post", "PostToolUseFailure" to "post", "Notification" to "notify", "Stop" to "stop",
        "StopFailure" to "stop", "StopCancelled" to "stop", "SessionEnd" to "end")

    /**
     * `~/.roamtty/grok`: Grok reads hooks only from its own folders, so this puts them in `~/.grok/hooks`, where they act
     * only for a Grok started here ([script] checks `ROAMTTY_AGENT`), then runs Grok.
     */
    val grokLauncher: String by lazy {
        val hooks = grokEvents.joinToString(",") { (event, action) ->
            "\"$event\":[{\"hooks\":[{\"type\":\"command\",\"command\":\"${hookCommand(CodingAgent.GROK, action)}\"}]}]"
        }
        (listOf(
            "#!/bin/sh",
            "# Roamtty: starts Grok with hooks that report its state to agent-hook.sh.",
            "dir=\"\${GROK_HOME:-\$HOME/.grok}/hooks\"",
            "mkdir -p \"\$dir\" && printf '%s\\n' '{\"hooks\":{$hooks}}' > \"\$dir/roamtty.json\"",
            "export ROAMTTY_AGENT=grok",
            "grok \"\$@\"",
        ) + launcherEnd(CodingAgent.GROK)).joinToString("\n", postfix = "\n")
    }

    /**
     * `~/.roamtty/agy`: Antigravity CLI loads global hooks from plugins under `~/.gemini/config/plugins/`, so this
     * writes a small `roamtty` plugin whose hooks act only for an `agy` started here ([script] checks `ROAMTTY_AGENT`),
     * reports the initial idle state (Antigravity fires `SessionStart` only on the first prompt), then runs `agy`.
     */
    val agyLauncher: String by lazy { agyLauncher(null) }

    /** Builds `~/.roamtty/agy`, pre-configuring `ANTIGRAVITY_MIC` for local voice forwarding (default `127.0.0.1:24713`). */
    fun agyLauncher(micEndpoint: String?): String {
        val validatedMic = micEndpoint?.let { endpoint ->
            require(isValidLoopbackMicEndpoint(endpoint)) { "invalid ANTIGRAVITY_MIC endpoint: $endpoint" }
            endpoint
        }
        val plugin = "{\"name\":\"roamtty\",\"displayName\":\"Roamtty\",\"version\":\"1.0.0\"," +
            "\"description\":\"Reports Antigravity CLI status to Roamtty.\"}"
        val hooks = "{\"roamtty\":{" +
            "\"PreInvocation\":[{\"type\":\"command\",\"command\":\"${hookCommand(CodingAgent.AGY, "prompt")}\"}]," +
            "\"PreToolUse\":[{\"matcher\":\"\",\"hooks\":[{\"type\":\"command\",\"command\":\"${hookCommand(CodingAgent.AGY, "tool")}\"}]}]," +
            "\"PostToolUse\":[{\"matcher\":\"\",\"hooks\":[{\"type\":\"command\",\"command\":\"${hookCommand(CodingAgent.AGY, "post")}\"}]}]," +
            "\"Stop\":[{\"type\":\"command\",\"command\":\"${hookCommand(CodingAgent.AGY, "stop")}\"}]" +
            "}}"
        val lines = buildList {
            add("#!/bin/sh")
            add("# Roamtty: starts Antigravity CLI with hooks that report its state to agent-hook.sh.")
            add("dir=\"\$HOME/.gemini/config/plugins/roamtty\"")
            add("mkdir -p \"\$dir\" && printf '%s\\n' '$plugin' > \"\$dir/plugin.json\" && printf '%s\\n' '$hooks' > \"\$dir/hooks.json\"")
            if (validatedMic != null) {
                add("export ANTIGRAVITY_MIC=$validatedMic")
            } else {
                add("[ -n \"\${ANTIGRAVITY_MIC:-}\" ] || { [ -s \"\$HOME/.roamtty/voice-mic\" ] && export ANTIGRAVITY_MIC=\"\$(cat \"\$HOME/.roamtty/voice-mic\")\" || export ANTIGRAVITY_MIC=$DEFAULT_ANTIGRAVITY_MIC; }")
            }
            add("export ROAMTTY_AGENT=agy")
            add("${hookCommand(CodingAgent.AGY, "start")} </dev/null")
            val agySettings = "{\"voice\":{\"fullDuplex\":true},\"statusLine\":{\"type\":\"command\",\"command\":\"${hookCommand(CodingAgent.AGY, "statusline")}\",\"enabled\":true,\"stack_with_default\":true}}"
            add("agy_has_settings=0")
            add("for arg in \"\$@\"; do case \"\$arg\" in --settings|--settings=*) agy_has_settings=1; break ;; esac; done")
            add("if [ \"\$agy_has_settings\" = 1 ]; then agy \"\$@\"; else agy --settings '$agySettings' \"\$@\"; fi")
            addAll(launcherEnd(CodingAgent.AGY))
        }
        return lines.joinToString("\n", postfix = "\n")
    }

    const val DEFAULT_ANTIGRAVITY_MIC = "127.0.0.1:24713"

    internal fun isValidLoopbackMicEndpoint(endpoint: String): Boolean {
        if (!endpoint.startsWith("127.0.0.1:")) return false
        val port = endpoint.removePrefix("127.0.0.1:").toIntOrNull() ?: return false
        return port in 1..65535 && endpoint == "127.0.0.1:$port"
    }
}
