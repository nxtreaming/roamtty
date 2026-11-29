package io.itermux.app

import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.rule.ServiceTestRule
import io.itermux.app.data.Host
import io.itermux.app.data.StoredPin
import io.itermux.desktop.DesktopPhase
import io.itermux.app.e2e.E2e
import io.itermux.ssh.Credentials
import io.itermux.ssh.Phase
import io.itermux.ssh.Prompt
import io.itermux.ssh.SessionMode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class DesktopSessionOriginUiTest {
    @get:Rule(order = 0) val compose = createAndroidComposeRule<MainActivity>()
    @get:Rule(order = 1) val serviceRule = ServiceTestRule()

    @Test fun editedLoginDesktopAndPictureInPictureStayOnTheirOwnTerminal() = runBlocking<Unit> {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue("Requires two independent SSH accounts and a desktop", args.containsKey("gHost"))
        val service = E2e.bind(serviceRule)
        E2e.prepareActivity(compose)
        val a = Host(name = "Original terminal", address = "127.0.0.1", port = 22228, username = "itermux_test",
            os = "LINUX", desktop = "yes", desktopProbedAt = System.currentTimeMillis())
        val passwordB = args.getString("gPassword")!!
        val b = a.copy(name = "Edited desktop", address = args.getString("gHost")!!, port = args.getString("gPort")!!.toInt(),
            username = args.getString("gUser")!!, encryptedPassword = E2e.app.vault.encrypt(passwordB.toByteArray(), "${a.id}:password"))
        val passwordA = InstrumentationRegistry.getInstrumentation().context.assets.open("test_password").bufferedReader().use { it.readText().trim() }
        val observers = mutableListOf<Job>()
        suspend fun open(host: Host, password: String) = withContext(Dispatchers.Main) {
            service.open(host, SessionMode.SHELL, Credentials(password.toByteArray()), preferMosh = false)
        }.also { session ->
            observers += launch { session.pending.collect {
                it?.answer?.complete(if (it.prompt is Prompt.VerifyHost) listOf("trust") else listOf(password))
            } }
            assertEquals(Phase.CONNECTED, E2e.connected(session))
        }
        fun click(tag: String) {
            E2e.waitTag(compose, tag)
            compose.onNodeWithTag(tag, useUnmergedTree = true).performClick()
        }
        fun requireOriginalLogin() {
            E2e.waitTag(compose, "connection-secret")
            E2e.waitText(compose, a.username + "@" + a.target().endpoint)
            compose.onNodeWithText(tr("取消")).performClick()
        }
        try {
            E2e.app.database.hosts().save(a)
            val original = open(a, passwordA)
            E2e.app.database.hosts().save(b)
            E2e.app.database.hosts().insertPin(StoredPin(b.target().endpoint, args.getString("gKeyType")!!, args.getString("gKey")!!))
            val edited = open(b, passwordB)
            click("home-session-${edited.id}")
            click("restore-dock")
            click("terminal-desktop")
            E2e.waitTag(compose, "pip-desktop")
            compose.waitUntil(50_000) { service.desktops[b.id]?.phase?.value is DesktopPhase.Connected }
            val live = requireNotNull(service.desktops[b.id])
            assertEquals(b.target().endpoint, live.host.target().endpoint)
            assertNotNull(live.hello.value)
            compose.activityRule.scenario.onActivity { it.onBackPressedDispatcher.onBackPressed() }
            click("home-session-desktop-${original.id}")
            requireOriginalLogin()
            click("home-session-${original.id}")
            E2e.waitTag(compose, "terminal")
            assertFalse("The edited host's picture is visible over the old terminal", E2e.exists(compose, hasTestTag("pip-desktop")))
            click("restore-dock")
            click("terminal-desktop")
            requireOriginalLogin()
            assertSame(live, service.desktops[b.id])
            assertTrue(live.phase.value is DesktopPhase.Connected)
        } finally {
            observers.forEach { it.cancel() }
            withContext(Dispatchers.Main) {
                service.desktops.close(b.id)
                service.sessions.value.filter { it.host.id == a.id }.forEach { service.close(it.id) }
            }
            E2e.app.database.hosts().delete(a.id)
        }
    }
}
