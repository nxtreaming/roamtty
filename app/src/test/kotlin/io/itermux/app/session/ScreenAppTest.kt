package io.itermux.app.session

import org.junit.Assert.assertEquals
import org.junit.Test

class ScreenAppTest {
    private fun detect(screen: String): ScreenApp {
        val rows = screen.trimIndent().lines()
        return ScreenApp.detect(rows, rows.indexOfFirst { "<cursor>" in it }.coerceAtLeast(0))
    }

    @Test fun codexVoiceRequiresTheSessionFieldOfTheFreshStatus() {
        val thread = "12345678-abcd-4321-abcd-123456789012"
        val other = "11111111-abcd-4321-abcd-123456789012"
        val rows = listOf("│ >_ OpenAI Codex (v0.172.0) │", "│ Model: GPT-6 │", "│ Directory: /shared │",
            "│ Session: " + thread.take(19) + " │", "│ " + thread.drop(19) + " │", "│ Forked from: $other │")
        assertEquals(thread, codexStatusThread(rows, "Session:\u001b[42C" + thread.take(19) + "\r\n│ " + thread.drop(19)))
        assertEquals(null, codexStatusThread(rows, "Session: $other\nForked from: $thread"))
        assertEquals(null, codexStatusThread(rows, "random output containing $thread"))
    }

    private val rule = "─".repeat(80)

    @Test fun claudeCodePromptBetweenRules() {
        assertEquals(ScreenApp.CLAUDE, detect("""
             ▐▛███▛█   Claude Code v2.1.292
            $rule
            ❯ <cursor>
            $rule
              ⏵⏵ auto mode on (shift+tab to cycle) · ← for agents
        """))
        // Default mode shows no footer at all; the framed prompt is enough.
        assertEquals(ScreenApp.CLAUDE, detect("""
            ⏺ Done.
            $rule
            ❯ fix the build <cursor>
            $rule
        """))
    }

    @Test fun codexFooter() {
        assertEquals(ScreenApp.CODEX, detect("""
              /review - review any changes and find issues

            › Ask Codex to do anything <cursor>

              GPT-6-Astra xhigh · Context 100% left · weekly 65% left
              ← for agents · ? for shortcuts                      ⚠ 2 warnings · f2 to view
        """))
        // A phone-wide screen cuts the footer before "Context", while Codex's own working row and question say
        // "esc to interrupt" and "? for shortcuts" as Claude Code does: the "› " prompt still tells.
        assertEquals(ScreenApp.CODEX, detect("""
            • Working (1m 48s • esc to interrupt)

            • Queued follow-up inputs
              ? 1 question
                ⇧← to answer

            › <cursor>Ask Codex to do anything                Esc

              GPT-6-Astra xhigh · ~/work/roamtty · Conte…
              ? for shortcuts
        """))
    }

    @Test fun grokBox() {
        assertEquals(ScreenApp.GROK, detect("""
              ╭──────────────────────────────────────────────────────────────────────────╮
              │ ❯ <cursor>                                                               │
              ╰────────────────────────────────────── Grok 4.7 (xhigh) · always-approve ─╯
                                                                        Grok Build  1.0.46
        """))
    }

    @Test fun geminiFooter() {
        assertEquals(ScreenApp.GEMINI, detect("""
            ╭──────────────────────────────────────────────────────────────╮
            │ >   Type your message or @path/to/file <cursor>              │
            ╰──────────────────────────────────────────────────────────────╯
            ~/proj            no sandbox            gemini-2.5-pro (100% context left)
        """))
    }

    @Test fun antigravityCliScreens() {
        // Wide default prompt between rules.
        assertEquals(ScreenApp.AGY, detect("""
                  ▄▀▀▄        Antigravity CLI 1.5.12
                 ▀▀▀▀▀▀       user@example.com
                ▀▀▀▀▀▀▀▀      Gemini 4 Neon (XHigh)
               ▄▀▀    ▀▀▄     ~/work/roamtty
              ▄▀▀      ▀▀▄
            $rule
            > <cursor>
            $rule
            ? for shortcuts                                         Gemini 4 Neon · xhigh
        """))
        // Narrow phone-wide screen in plan mode.
        assertEquals(ScreenApp.AGY, detect("""
            ──────────────────────────────────────────
            > Plan mode: research & plan only (shi...<cursor>
            ──────────────────────────────────────────
            ? for shortcuts                       plan
        """))
        // Permission prompt while running a tool.
        assertEquals(ScreenApp.AGY, detect("""
            Requesting permission for:
               rm -f /tmp/test
            Run this command?
            > 1. Yes, run command<cursor>
              2. No, cancel
              ↑/↓ Navigate · tab Amend · ctrl+g edit/expand command
            esc to cancel                                           Gemini 4 Neon · xhigh
        """))
        // Even with a hyphenated Gemini model selected, agy's framed prompt stays AGY.
        assertEquals(ScreenApp.AGY, detect("""
            $rule
            > <cursor>
            $rule
            ? for shortcuts                                        gemini-2.5-pro · xhigh
        """))
    }

    @Test fun shellAfterAnAgentQuit() {
        // Claude's banner stays on screen after it exits, but the cursor is on a shell prompt below.
        assertEquals(ScreenApp.SHELL, detect("""
             ▐▛███▛█   Claude Code v2.1.292
            $rule
            ❯ /exit
            $rule
              ⏵⏵ auto mode on (shift+tab to cycle)
            Resume this session with: claude --resume 1234
            (base)
            v@dev:~/work/roamtty$
            $ ls
            README.md  app  docs
            build.gradle.kts  settings.gradle.kts
            v@dev:~/work/roamtty$ <cursor>
        """))
        assertEquals(ScreenApp.SHELL, detect("v@dev:~$ <cursor>"))
    }
}
