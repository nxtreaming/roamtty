package io.itermux.app.ui

import io.itermux.app.EnglishText
import io.itermux.app.session.AgentSessionUsage
import io.itermux.app.session.CodingAgent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SessionUsageFooterTest {
    @Test fun fullAgentCardAlwaysShowsUsageFooterEvenWithoutTelemetry() {
        assertTrue(shouldShowSessionUsageFooter(CodingAgent.CLAUDE, compact = false, usage = null))
        assertTrue(shouldShowSessionUsageFooter(CodingAgent.CODEX, compact = false, usage = AgentSessionUsage(CodingAgent.CODEX)))
    }

    @Test fun compactPlainTerminalHidesUsageFooter() {
        assertFalse(shouldShowSessionUsageFooter(kind = null, compact = true, usage = null))
        assertFalse(shouldShowSessionUsageFooter(kind = null, compact = false, usage = null))
    }

    @Test fun compactAgentCardShowsUsageFooterOnlyWhenUsageDataExists() {
        assertFalse(shouldShowSessionUsageFooter(CodingAgent.CLAUDE, compact = true, usage = null))
        assertFalse(shouldShowSessionUsageFooter(CodingAgent.CLAUDE, compact = true, usage = AgentSessionUsage(CodingAgent.CLAUDE)))
        assertTrue(shouldShowSessionUsageFooter(
            CodingAgent.CLAUDE,
            compact = true,
            usage = AgentSessionUsage(CodingAgent.CLAUDE, contextUsed = 12_000L, contextLimit = 200_000L),
        ))
        assertTrue(shouldShowSessionUsageFooter(
            CodingAgent.CODEX,
            compact = true,
            usage = AgentSessionUsage(CodingAgent.CODEX, sessionInput = 4_000L),
        ))
    }

    @Test fun emptyUsageCopyHasEnglishTranslation() {
        assertEquals("No usage yet", EnglishText.values["暂无用量"])
    }
}
