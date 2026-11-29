package io.itermux.app

import android.content.Intent
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.rule.ServiceTestRule
import io.itermux.app.data.Host
import io.itermux.app.data.sessionLogin
import io.itermux.app.e2e.E2e
import io.itermux.app.ui.connectedTo
import io.itermux.app.ui.openTmuxNames
import io.itermux.app.ui.tmuxCard
import io.itermux.app.data.StoredPin
import io.itermux.app.session.*
import io.itermux.ssh.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith

/** Two-process test driven ONLY by scripts/process-death-test.ps1 on disposable emulators. */
@RunWith(AndroidJUnit4::class)
class ProcessDeathTest {
    @get:Rule val serviceRule = ServiceTestRule()
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val context get() = instrumentation.targetContext
    private val app get() = context.applicationContext as ItermuxApp
    private fun requireStage(stage: String) {
        val args = InstrumentationRegistry.getArguments()
        val isolatedPhone = context.packageName == "com.roamtty.app.e2e" && args.getString("isolatedDeviceLifecycle") == "true"
        Assume.assumeTrue(android.os.Build.HARDWARE in listOf("ranchu", "goldfish") || isolatedPhone)
        Assume.assumeTrue(args.getString("lifecycleStage") == stage)
    }
    private fun service(): SessionService = (serviceRule.bindService(Intent(context, SessionService::class.java)) as SessionService.LocalBinder).service
    private suspend fun connected(session: TerminalConnection) {
        val state = withTimeout(20_000) { session.state.first { it.phase == Phase.CONNECTED || !it.active } }
        assertEquals("${session.mode}: ${state.message}", Phase.CONNECTED, state.phase)
    }
    private fun CoroutineScope.answer(session: TerminalConnection, password: String) = launch {
        session.pending.collect { it?.answer?.complete(if (it.prompt is Prompt.VerifyHost) listOf("trust") else listOf(password)) }
    }
    private suspend fun awaitText(session: TerminalConnection, marker: String) = withTimeout(8000) {
        while (!withContext(Dispatchers.Main) { session.getEmulator().screen.transcriptText }.contains(marker)) delay(50)
    }
    private suspend fun CoroutineScope.checkOriginalTmux(service: SessionService, previous: TerminalConnection, password: String) {
        val tmux = withContext(Dispatchers.Main) { service.reconnect(previous.id, Credentials(password.toByteArray())) }
        val prompts = answer(tmux, password)
        try {
            connected(tmux)
            assertEquals(previous.remoteSessionName, tmux.remoteSessionName)
            withContext(Dispatchers.Main) { tmux.write("\u0003") }
            delay(250)
            // A fresh prefix proves this is a response after reconnection, even when tmux repaints its old scrollback.
            val marker = "RESTORED_${java.util.UUID.randomUUID()}"
            withContext(Dispatchers.Main) { tmux.write("printf '\\n%s=%s\\n' '$marker' \"\$ITERMUX_PROCESS_RESTORE\"\r") }
            awaitText(tmux, "$marker=restored_567")
        } finally { prompts.cancel() }
    }

    @Test fun prepare(): Unit = runBlocking {
        requireStage("prepare")
        ActivityScenario.launch(MainActivity::class.java).use {
            val service = service()
            val password = instrumentation.context.assets.open("test_password").bufferedReader().use { it.readText().trim() }
            val host = Host(id = "itermux-lifecycle-test-host", name = "Lifecycle fixture", address = "127.0.0.1", port = 22228, username = "itermux_test", mode = "TMUX")
            app.database.hosts().forgetPin(host.target().endpoint)
            app.database.hosts().save(host.copy(encryptedPassword = app.vault.encrypt(password.toByteArray(), "${host.id}:password")))
            val shell = withContext(Dispatchers.Main) { service.open(host, SessionMode.SHELL, Credentials(password.toByteArray())) }
            val tmux = withContext(Dispatchers.Main) { service.open(host, SessionMode.TMUX, Credentials(password.toByteArray())) }
            val prompts = listOf(answer(shell, password), answer(tmux, password))
            try {
                connected(shell); connected(tmux)
                withContext(Dispatchers.Main) {
                    shell.rename("Preserved shell"); tmux.rename("Preserved tmux")
                    shell.draft = "NEVER_REPLAY_AFTER_DEATH"
                }
                withContext(Dispatchers.Main) { tmux.write("export ITERMUX_PROCESS_RESTORE=restored_567; printf '\\nPROCESS_%s\\n' 'READY'; sleep 60\r") }
                awaitText(tmux, "PROCESS_READY")
                val args = InstrumentationRegistry.getArguments()
                args.getString("editedHostPort")?.toInt()?.let { port ->
                    val edited = host.copy(name = "Edited SSH fixture", port = port,
                        encryptedPassword = app.vault.encrypt("test-only".toByteArray(), "${host.id}:password"))
                    app.database.hosts().save(edited)
                    app.database.hosts().insertPin(StoredPin(edited.target().endpoint,
                        requireNotNull(args.getString("editedHostKeyType")), requireNotNull(args.getString("editedHostKey"))))
                }
                java.io.File(context.getExternalFilesDir(null), "lifecycle-tmux.txt").writeText(tmux.remoteSessionName)
                java.io.File(context.getExternalFilesDir(null), "lifecycle-ready.txt").writeText(android.os.Process.myPid().toString())
                // The external driver now kills this process, including ordinary SSH and the runner.
                withTimeout(90_000) { awaitCancellation() }
            } finally { prompts.forEach { it.cancel() }; withContext(Dispatchers.Main) { service.disconnectAll() } }
        }
    }
    @Test fun recover() = runBlocking {
        requireStage("recover")
        // The session list reconnects reachable hosts automatically. Inspect the journal before opening it.
        ActivityScenario.launch(androidx.activity.ComponentActivity::class.java).use {
            val service = service()
            service.awaitRestoration()
            val restored = service.sessions.value.filter { it.host.id == "itermux-lifecycle-test-host" }
            assertEquals(2, restored.size)
            assertEquals(setOf("Preserved shell", "Preserved tmux"), restored.map { it.title.value }.toSet())
            assertEquals(setOf(SessionMode.SHELL, SessionMode.TMUX), restored.map { it.mode }.toSet())
            restored.forEach {
                assertEquals("Never pretend a dead socket is connected", Phase.DISCONNECTED, it.state.value.phase)
                assertEquals("", it.draft)
                assertFalse(it.getEmulator().screen.transcriptText.contains("PROCESS_READY"))
            }
            val host = requireNotNull(app.database.hosts().find("itermux-lifecycle-test-host"))
            val password = app.vault.decrypt(requireNotNull(host.encryptedPassword), "${host.id}:password").toString(Charsets.UTF_8)
            try {
                checkOriginalTmux(service, restored.single { it.mode == SessionMode.TMUX }, password)
            } finally {
                withContext(Dispatchers.Main) { restored.forEach { service.close(it.id) } }
                app.database.hosts().delete(host.id)
            }
        }
    }
    @Test fun openingTheSessionListAfterHostEditKeepsTheOriginalSshLogin() = runBlocking {
        requireStage("recover-edited")
        ActivityScenario.launch(MainActivity::class.java).use {
            val service = service()
            service.awaitRestoration()
            val hostId = "itermux-lifecycle-test-host"
            val changed = requireNotNull(app.database.hosts().find(hostId))
            val restored = service.sessions.value.filter { it.host.id == hostId }
            try {
                val shell = restored.single { it.mode == SessionMode.SHELL }
                if (shell.host.port == changed.port) {
                    // Wait for evidence from the other SSH server if the sessions list redirected this card.
                    withTimeout(30_000) {
                        while (withContext(Dispatchers.Main) {
                                val current = service.sessions.value.single { it.id == shell.id }
                                "KEY_ECHO_READY" !in current.getEmulator().screen.transcriptText
                            }) delay(50)
                    }
                    fail("The previous shell card automatically authenticated to the edited SSH server and received KEY_ECHO_READY")
                }
                assertEquals(2, restored.size)
                restored.forEach { card ->
                    assertEquals(22228, card.host.port)
                    assertNull("The changed target's stored password must not be available on this card", card.host.encryptedPassword)
                    assertEquals(Phase.DISCONNECTED, card.state.value.phase)
                    assertTrue(card.draft.isEmpty())
                }
                val password = instrumentation.context.assets.open("test_password").bufferedReader().use { it.readText().trim() }
                checkOriginalTmux(service, restored.single { it.mode == SessionMode.TMUX }, password)
            } finally {
                withContext(Dispatchers.Main) { restored.forEach { service.close(it.id) } }
                app.database.hosts().delete(hostId)
            }
        }
    }

    @Test fun twoSshLoginsCanAttachAndEndOnlyTheirOwnIdenticallyNamedTmux() = runBlocking {
        E2e.requireFixture()
        ActivityScenario.launch(androidx.activity.ComponentActivity::class.java).use {
            val service = service()
            val passwordA = instrumentation.context.assets.open("test_password").bufferedReader().use { it.readText().trim() }
            val a = Host(name = "Original tmux host", address = "127.0.0.1", port = 22228, username = "itermux_test")
            val b = a.copy(name = "Edited tmux host", port = E2e.port, username = E2e.USER)
            val createdOnB = mutableListOf<String>()
            val opened = mutableListOf<TerminalConnection>()
            val observers = mutableListOf<Job>()
            suspend fun start(host: Host, password: String, mode: SessionMode, attach: String? = null): TerminalConnection {
                val card = withContext(Dispatchers.Main) { service.open(host, mode, Credentials(password.toByteArray()), attach = attach) }
                opened += card
                observers += answer(card, password)
                connected(card)
                return card
            }
            suspend fun command(shell: TerminalConnection, instruction: String) {
                val marker = "TEST_${java.util.UUID.randomUUID().toString().take(8)}"
                withContext(Dispatchers.Main) { shell.write("$instruction && printf '\\n%s-%s\\n' '$marker' OK\r") }
                awaitText(shell, "$marker-OK")
            }
            val shellA = start(a, passwordA, SessionMode.SHELL)
            val shellB = start(b, E2e.password, SessionMode.SHELL)
            try {
                app.database.hosts().save(b)
                assertSame(shellB, service.sessions.value.connectedTo(b))
                for (force in listOf(false, true)) {
                    val original = start(a, passwordA, SessionMode.TMUX)
                    val name = original.remoteSessionName
                    assertTrue(name.matches(Regex("roamtty-[0-9a-f]{12}")))
                    command(shellB, "tmux -u new-session -d -s '$name'")
                    createdOnB += name
                    assertNull(service.sessions.value.tmuxCard(b, name))
                    assertFalse(name in service.sessions.value.openTmuxNames(b))
                    val peer = start(b, E2e.password, SessionMode.TMUX, attach = name)
                    assertSame(peer, service.sessions.value.tmuxCard(b, name))
                    assertSame(original, service.sessions.value.tmuxCard(a, name))
                    withContext(Dispatchers.Main) {
                        service.close(peer.id) // Detaches from B's external session.
                        service.disconnectLocal(original.id, forgetCard = false)
                    }
                    withTimeout(8_000) { original.state.first { !it.active } }
                    val login = original.host.sessionLogin(b)
                    assertEquals(a.target(), login.target())
                    val credentials = Credentials(passwordA.toByteArray())
                    val failure = try {
                        if (force) service.forceDelete(original.id, credentials)
                        else service.terminate(original.id, credentials) { listOf("trust") }
                    } finally { credentials.clear() }
                    assertNull(failure)
                    command(shellA, "! tmux -u has-session -t '=$name' 2>/dev/null")
                    command(shellB, "tmux -u has-session -t '=$name'")
                }
            } finally {
                createdOnB.forEach { name -> command(shellB, "tmux -u kill-session -t '=$name'") }
                withContext(Dispatchers.Main) { opened.forEach { service.close(it.id) } }
                observers.forEach { it.cancel() }
                app.database.hosts().delete(a.id)
            }
        }
    }
}
