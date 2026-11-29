package io.itermux.app

import android.content.Context
import android.content.Intent
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.rule.ServiceTestRule
import io.itermux.app.data.Host
import io.itermux.app.data.StoredPin
import io.itermux.app.session.SessionService
import io.itermux.ssh.Credentials
import io.itermux.ssh.Phase
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class LegacySessionLoginUiTest {
    @get:Rule val compose = createEmptyComposeRule()
    @get:Rule val serviceRule = ServiceTestRule()

    @Test fun unknownOriginRequiresAnExplicitLoginBeforeTheOldCardCanUseSsh() = runBlocking<Unit> {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue("Requires the isolated SSH echo server", args.containsKey("editedHostPort"))
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val app = context.applicationContext as ItermuxApp
        val initial = Host(name = "Current host", address = "127.0.0.1", port = args.getString("editedHostPort")!!.toInt(), username = "itermux_test")
        val host = initial.copy(encryptedPassword = app.vault.encrypt("test-only".toByteArray(), "${initial.id}:password"))
        val shell = UUID.randomUUID().toString()
        val tmux = UUID.randomUUID().toString()
        val journal = context.getSharedPreferences("session-journal", Context.MODE_PRIVATE)
        val previous = journal.getString("sessions", "[]")
        fun old(id: String, mode: String) = JSONObject().put("id", id).put("hostId", host.id).put("mode", mode)
        try {
            app.database.hosts().save(host)
            app.database.hosts().insertPin(StoredPin(host.target().endpoint, args.getString("editedHostKeyType")!!, args.getString("editedHostKey")!!))
            journal.edit().putString("sessions", JSONArray().put(old(shell, "SHELL")).put(old(tmux, "TMUX")).toString()).commit()
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                val service = (serviceRule.bindService(Intent(context, SessionService::class.java)) as SessionService.LocalBinder).service
                service.awaitRestoration()
                val original = service.sessions.value.single { it.id == shell }
                assertFalse(original.sourceConfirmed)
                val dummy = Credentials("test-only".toByteArray())
                try {
                    assertNotNull(service.terminate(tmux, dummy) { fail("An unconfirmed card attempted a remote login"); null })
                    assertNotNull(service.forceDelete(tmux, dummy))
                } finally { dummy.clear() }
                assertFalse(service.sessions.value.any { it.id == tmux })
                suspend fun openCard() {
                    compose.waitUntil(10_000) { compose.onAllNodesWithTag("home-session-$shell").fetchSemanticsNodes().isNotEmpty() }
                    compose.onNodeWithTag("home-session-$shell").performClick()
                    val prompt = trf("旧版未记录这张会话卡的登录目标。使用 %s？", host.username + "@" + host.target().endpoint)
                    compose.waitUntil(10_000) { compose.onAllNodesWithText(prompt).fetchSemanticsNodes().isNotEmpty() }
                }
                openCard()
                compose.onNodeWithText(tr("取消")).performClick()
                assertFalse(original.sourceConfirmed)
                assertEquals(Phase.DISCONNECTED, original.state.value.phase)
                scenario.onActivity { it.onBackPressedDispatcher.onBackPressed() }
                openCard()
                compose.onNodeWithText(tr("确认并连接")).performClick()
                withTimeout(20_000) {
                    while (withContext(Dispatchers.Main) {
                            val current = service.sessions.value.single { it.id == shell }
                            !current.sourceConfirmed || "KEY_ECHO_READY" !in current.getEmulator().screen.transcriptText
                        }) delay(50)
                }
                assertTrue(JSONArray(journal.getString("sessions", "[]")).getJSONObject(0).getBoolean("sourceConfirmed"))
                withContext(Dispatchers.Main) { service.close(shell) }
            }
        } finally {
            journal.edit().putString("sessions", previous).commit()
            app.database.hosts().delete(host.id)
        }
    }
}
