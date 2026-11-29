package io.itermux.app.voice

import io.itermux.app.data.Host
import io.itermux.app.login.PendingPrompt
import io.itermux.desktop.*
import io.itermux.ssh.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.MutableStateFlow
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.InputStream
import java.io.OutputStream
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Collections
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class VoiceConnectionRegistryTest {

    private companion object {
        const val CODEX_THREAD = "00000000-0000-4000-8000-000000000001"
    }

    private fun testHost(id: String = "host-1") = Host(
        id = id,
        name = "test-mac",
        address = "127.0.0.1",
        username = "tester",
    )

    private class FakeAudioBackend(
        private val startMicOk: Boolean = true,
        private val releaseDelayMs: Long = 0L,
        private val events: MutableList<String>? = null,
        private val bluetoothAvailable: Boolean = false,
        private val label: String = "engine",
        private val onSpeakerFinish: ((() -> Unit) -> Unit) = { it() },
    ) : VoiceAudioBackend {
        override var muted: Boolean = false
        val released = AtomicBoolean(false)
        val silenced = AtomicBoolean(false)
        val beginRoutes = CopyOnWriteArrayList<AudioRoute>()
        val spkOpusPackets = CopyOnWriteArrayList<VoiceOpusPacket>()
        @Volatile var mockStats: VoiceStats? = null
        override fun isBluetoothAvailable(): Boolean = bluetoothAvailable
        override fun beginSession(route: AudioRoute) {
            beginRoutes += route
            events?.add("$label.beginSession:$route")
        }
        override fun applyRoute(route: AudioRoute) { events?.add("$label.applyRoute:$route") }
        override fun silenceForHangup() {
            muted = true
            silenced.set(true)
            events?.add("$label.silenceForHangup")
        }
        override fun startMic(streamId: Long, sampleRate: Int, channels: Int): Boolean {
            events?.add("$label.startMic:$streamId")
            return startMicOk
        }
        override fun stopMic(streamId: Long?) { events?.add("$label.stopMic") }
        override fun startSpeaker(streamId: Long, sampleRate: Int, channels: Int): String? = null
        override fun writeSpeaker(streamId: Long, pcm: ByteArray, offset: Int, length: Int) {}
        override fun writeSpeakerOpus(streamId: Long, packet: VoiceOpusPacket) { spkOpusPackets += packet }
        override fun speakerStats(streamId: Long, nowMs: Long): VoiceStats? = mockStats
        override fun clearSpeaker(streamId: Long, turn: Long?) = true
        override fun finishSpeaker(streamId: Long, onDrained: () -> Unit) = onSpeakerFinish(onDrained)
        override fun stopSpeaker(streamId: Long?) {}
        override fun release() {
            if (releaseDelayMs > 0) Thread.sleep(releaseDelayMs)
            events?.add("$label.release")
            released.set(true)
        }
    }

    private open class LocalVoiceHost : RemoteHost {
        override suspend fun probePlugins(): Set<HostPlugin>? = null
        override suspend fun probeDesktop() = HostDesktop("no", "Linux x86_64", "roamtty-desktop 0.9.9 proto 1")
        override suspend fun run(script: String, timeoutMs: Long, onLine: (String) -> Unit): Int = 0
        override suspend fun runCommand(command: String, timeoutMs: Long, onLine: (String) -> Unit): Int = 0
    }

    /** Bidirectional piped RemoteStream that records incoming client frames and detects close ordering. */
    private class PipedRemoteStream(
        private val events: MutableList<String>? = null,
        private val beforeWrite: () -> Unit = {},
        private val onClose: () -> Unit = {},
    ) : RemoteStream {
        val serverToClient = PipedOutputStream()
        override val input: InputStream = PipedInputStream(serverToClient, 64 * 1024)

        val clientToServer = PipedInputStream(64 * 1024)
        private val rawOut = PipedOutputStream(clientToServer)
        val receivedFrames = CopyOnWriteArrayList<Frame>()
        val shutdownReceived = CountDownLatch(1)

        override val output: OutputStream = object : OutputStream() {
            override fun write(b: Int) { rawOut.write(b) }
            override fun write(b: ByteArray, off: Int, len: Int) { beforeWrite(); rawOut.write(b, off, len) }
            override fun flush() { rawOut.flush() }
            override fun close() { rawOut.close() }
        }
        override val errors: InputStream = ByteArrayInputStream(ByteArray(0))
        @Volatile override var closed: Boolean = false
        @Volatile override var exitStatus: Int? = null

        private val reader = Thread({
            try {
                while (true) {
                    val f = DesktopProtocol.read(clientToServer) ?: break
                    receivedFrames.add(f)
                    if (f.type == DesktopProtocol.CONFIG) {
                        val json = runCatching { JSONObject(String(f.payload, Charsets.UTF_8)) }.getOrNull()
                        if (json?.optBoolean("shutdown") == true) {
                            events?.add("server.receivedShutdown")
                            shutdownReceived.countDown()
                        }
                    }
                }
            } catch (_: Exception) {
            }
        }, "test-voice-server-rx").apply { isDaemon = true; start() }

        fun sendLine(line: String) {
            serverToClient.write("$line\n".toByteArray(Charsets.UTF_8))
            serverToClient.flush()
        }

        fun sendFrame(type: Int, payload: ByteArray) {
            serverToClient.write(DesktopProtocol.frame(type, payload))
            serverToClient.flush()
        }

        fun closeServerStdout(status: Int = 0) {
            exitStatus = status
            runCatching { serverToClient.close() }
        }

        override fun close() {
            if (!closed) {
                closed = true
                onClose()
                events?.add("stream.close")
            }
            runCatching { serverToClient.close() }
            runCatching { rawOut.close() }
            runCatching { input.close() }
            runCatching { clientToServer.close() }
        }
    }

    private fun helloJson(port: Int = 24713, session: String = "sess-1"): String =
        """{"proto":1,"ver":"0.9.9","os":"linux","mode":"voice","mic_port":$port,"session":"$session","resume_token":"tok123","codecs":["pcm16"]}"""

    private fun le(size: Int, fill: ByteBuffer.() -> Unit): ByteArray =
        ByteBuffer.allocate(size).order(ByteOrder.LITTLE_ENDIAN).apply(fill).array()

    @Test fun hangupSendsShutdownBeforeStreamCloseAndEngineRelease() = runBlocking {
        val events = Collections.synchronizedList(mutableListOf<String>())
        val stream = PipedRemoteStream(events)
        val readyLatch = CountDownLatch(1)
        val endedLatch = CountDownLatch(1)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val audio = FakeAudioBackend(releaseDelayMs = 80L, events = events)

        val remote = object : RemoteHost {
            override suspend fun probePlugins(): Set<HostPlugin>? = null
            override suspend fun probeDesktop(): HostDesktop = HostDesktop("yes", "Linux x86_64", "roamtty-desktop 0.9.9 proto 1")
            override suspend fun run(script: String, timeoutMs: Long, onLine: (String) -> Unit): Int = 0
            override suspend fun runCommand(command: String, timeoutMs: Long, onLine: (String) -> Unit): Int = 0
            override suspend fun openStream(command: String): RemoteStream {
                stream.sendLine(helloJson())
                return stream
            }
        }
        val transport = fakeTransport(remote)
        val conn = VoiceConnection(
            host = testHost(),
            sessionId = "s-1",
            scope = scope,
            password = "secret",
            passphrase = "",
            tmuxSessions = { emptyList() },
            onReady = { _, _ -> readyLatch.countDown(); VoiceReadyOutcome.INJECTED },
            onEnded = { endedLatch.countDown() },
            transport = transport,
            engineFactory = { _, _, _, _, _, _ -> audio },
            shutdownGraceMs = 300L,
            mainDispatcher = Dispatchers.Unconfined,
        )

        // Close server stdout as soon as server receives shutdown: true (tests early EOF exit too!)
        val eofResponder = Thread {
            if (stream.shutdownReceived.await(3, TimeUnit.SECONDS)) {
                stream.closeServerStdout(0)
            }
        }.apply { isDaemon = true; start() }

        conn.start(VoiceMode.LIVE, AudioRoute.SPEAKER)
        assertTrue("onReady must fire", readyLatch.await(3, TimeUnit.SECONDS))
        assertTrue(conn.startKeySent)

        conn.hangup()
        assertTrue("server must receive CONFIG {shutdown:true}", stream.shutdownReceived.await(2, TimeUnit.SECONDS))
        assertTrue("connection must end", endedLatch.await(3, TimeUnit.SECONDS))
        eofResponder.join(1000)
        scope.cancel()

        val shutdownIdx = events.indexOf("server.receivedShutdown")
        val closeIdx = events.indexOf("stream.close")
        val releaseIdx = events.indexOf("engine.release")
        assertTrue("events=$events", shutdownIdx >= 0 && closeIdx > shutdownIdx)
        assertTrue("engine.release must not block before shutdown arrives: $events", releaseIdx > shutdownIdx)
        assertEquals(0, conn.currentSshQueued)
    }

    @Test fun missedSshPingsFlagNetworkPoor() = runBlocking {
        val stream = PipedRemoteStream()
        val readyLatch = CountDownLatch(1)
        val endedLatch = CountDownLatch(1)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

        val remote = object : RemoteHost {
            override suspend fun probePlugins(): Set<HostPlugin>? = null
            override suspend fun probeDesktop(): HostDesktop = HostDesktop("yes", "Linux x86_64", "roamtty-desktop 0.9.9 proto 1")
            override suspend fun run(script: String, timeoutMs: Long, onLine: (String) -> Unit): Int = 0
            override suspend fun runCommand(command: String, timeoutMs: Long, onLine: (String) -> Unit): Int = 0
            override suspend fun openStream(command: String): RemoteStream {
                stream.sendLine(helloJson())
                return stream
            }
        }
        val conn = VoiceConnection(
            host = testHost(),
            sessionId = "s-poor",
            scope = scope,
            password = "",
            passphrase = "",
            tmuxSessions = { emptyList() },
            onReady = { _, _ -> readyLatch.countDown(); VoiceReadyOutcome.INJECTED },
            onEnded = { endedLatch.countDown() },
            transport = fakeTransport(remote),
            engineFactory = { _, _, _, _, _, _ -> FakeAudioBackend() },
            shutdownGraceMs = 80L,
            mainDispatcher = Dispatchers.Unconfined,
        )

        conn.start(VoiceMode.LIVE, AudioRoute.SPEAKER)
        assertTrue(readyLatch.await(3, TimeUnit.SECONDS))
        assertFalse(conn.ui.value.networkPoor)

        // Without server PONG replies, two missed pings mark the link unstable.
        val deadline = System.currentTimeMillis() + 3_000L
        while (!conn.ui.value.networkPoor && System.currentTimeMillis() < deadline) {
            delay(50)
        }
        assertTrue("unanswered pings must flag networkPoor", conn.ui.value.networkPoor)

        conn.hangup()
        stream.closeServerStdout(0)
        assertTrue(endedLatch.await(3, TimeUnit.SECONDS))
        scope.cancel()
        assertFalse(conn.ui.value.networkPoor)
    }

    @Test fun onDestroyScopeCancelStillDeliversShutdownFrame() = runBlocking {
        val events = Collections.synchronizedList(mutableListOf<String>())
        val stream = PipedRemoteStream(events)
        val readyLatch = CountDownLatch(1)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

        val remote = object : RemoteHost {
            override suspend fun probePlugins(): Set<HostPlugin>? = null
            override suspend fun probeDesktop(): HostDesktop = HostDesktop("yes", "Linux x86_64", "roamtty-desktop 0.9.9 proto 1")
            override suspend fun run(script: String, timeoutMs: Long, onLine: (String) -> Unit): Int = 0
            override suspend fun runCommand(command: String, timeoutMs: Long, onLine: (String) -> Unit): Int = 0
            override suspend fun openStream(command: String): RemoteStream {
                stream.sendLine(helloJson())
                return stream
            }
        }
        val registry = VoiceRegistry(
            scope = scope,
            tmuxSessionsForHost = { emptyList() },
            onChange = {},
            connectionFactory = { host, sid, pw, pp, tmux, onReady, onEnded, onNotice, isOwner ->
                VoiceConnection(
                    host = host, sessionId = sid, scope = scope, password = pw, passphrase = pp,
                    tmuxSessions = tmux, onReady = onReady, onEnded = onEnded, onNotice = onNotice, isCurrentOwner = isOwner,
                    transport = fakeTransport(remote),
                    engineFactory = { _, _, _, _, _, _ -> FakeAudioBackend(events = events) },
                    shutdownGraceMs = 200L, mainDispatcher = Dispatchers.Unconfined,
                )
            },
        )
        registry.start(testHost(), "s-destroy", "", "", VoiceMode.LIVE, AudioRoute.SPEAKER) { _, _ ->
            readyLatch.countDown()
            VoiceReadyOutcome.INJECTED
        }
        assertTrue(readyLatch.await(3, TimeUnit.SECONDS))

        // Simulate SessionService.onDestroy(): closeAll() immediately followed by scope.cancel().
        registry.closeAll()
        scope.cancel()

        assertTrue("shutdown frame must still reach host after scope.cancel()", stream.shutdownReceived.await(2, TimeUnit.SECONDS))
        stream.closeServerStdout(0)
    }

    @Test fun registryEmitsFailureNotificationEvenWhenConnectionRemovedImmediately() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val receivedFailures = CopyOnWriteArrayList<VoiceFailure>()
        val failureLatch = CountDownLatch(1)

        val remote = object : RemoteHost {
            override suspend fun probePlugins(): Set<HostPlugin>? = null
            override suspend fun probeDesktop(): HostDesktop? = null // triggers deterministic failure
            override suspend fun run(script: String, timeoutMs: Long, onLine: (String) -> Unit): Int = 0
            override suspend fun runCommand(command: String, timeoutMs: Long, onLine: (String) -> Unit): Int = 0
        }
        val registry = VoiceRegistry(
            scope = scope,
            tmuxSessionsForHost = { emptyList() },
            onChange = {},
            connectionFactory = { host, sid, pw, pp, tmux, onReady, onEnded, onNotice, isOwner ->
                VoiceConnection(
                    host = host, sessionId = sid, scope = scope, password = pw, passphrase = pp,
                    tmuxSessions = tmux, onReady = onReady, onEnded = onEnded, onNotice = onNotice, isCurrentOwner = isOwner,
                    transport = fakeTransport(remote),
                    engineFactory = { _, _, _, _, _, _ -> FakeAudioBackend() },
                    mainDispatcher = Dispatchers.Unconfined,
                )
            },
        )
        val collector = launch(Dispatchers.Unconfined) {
            registry.failures.collect {
                receivedFailures += it
                failureLatch.countDown()
            }
        }
        registry.start(testHost("h-fail"), "s-fail", "pw", "", VoiceMode.LIVE, AudioRoute.SPEAKER) { _, _ ->
            VoiceReadyOutcome.INJECTED
        }
        assertTrue("failure SharedFlow must deliver error message", failureLatch.await(3, TimeUnit.SECONDS))
        val f = receivedFailures.single()
        assertEquals("h-fail", f.hostId)
        assertEquals("s-fail", f.sessionId)
        assertTrue(f.message.isNotBlank())
        // Registry still cleaned up the failed entry
        assertNull(registry["h-fail"])
        collector.cancel()
        scope.cancel()
    }

    @Test fun protoUnsupportedInstallsOnlyOnceAndPersistsDesktopPlugin() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val installCount = AtomicInteger(0)
        val persistedCount = AtomicInteger(0)
        val failureLatch = CountDownLatch(1)

        val remote = object : RemoteHost {
            override suspend fun probePlugins(): Set<HostPlugin>? = null
            override suspend fun probeDesktop(): HostDesktop = HostDesktop("yes", "Linux x86_64", "roamtty-desktop 0.9.9 proto 1")
            override suspend fun run(script: String, timeoutMs: Long, onLine: (String) -> Unit): Int = 0
            override suspend fun runCommand(command: String, timeoutMs: Long, onLine: (String) -> Unit): Int = 0
            override suspend fun openStream(command: String): RemoteStream = PipedRemoteStream().apply {
                sendLine("""{"error":"proto_unsupported","detail":"need proto 2"}""")
                closeServerStdout(1)
            }
        }
        val transport = fakeTransport(
            remote = remote,
            onInstall = { installCount.incrementAndGet(); null },
            onMarkInstalled = { persistedCount.incrementAndGet() },
        )
        val conn = VoiceConnection(
            host = testHost(),
            sessionId = "s-proto",
            scope = scope,
            password = "",
            passphrase = "",
            tmuxSessions = { emptyList() },
            onReady = { _, _ -> VoiceReadyOutcome.INJECTED },
            onEnded = { failureLatch.countDown() },
            transport = transport,
            engineFactory = { _, _, _, _, _, _ -> FakeAudioBackend() },
            mainDispatcher = Dispatchers.Unconfined,
        )
        conn.start(VoiceMode.LIVE, AudioRoute.SPEAKER)
        assertTrue(failureLatch.await(3, TimeUnit.SECONDS))
        assertEquals("proto_unsupported must only reinstall once", 1, installCount.get())
        assertEquals("successful headless install must persist HostPlugin.DESKTOP", 1, persistedCount.get())
        assertTrue(conn.ui.value.phase is VoiceCallPhase.Failed)
        scope.cancel()
    }

    @Test fun closingDuringEnvInjectSkipsOnReadyAndRapidReconnectPreventsStaleClear() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val injectEntered = CountDownLatch(1)
        val releaseInject = CountDownLatch(1)
        val onReadyCalls = AtomicInteger(0)
        val clearScripts = CopyOnWriteArrayList<String>()
        val endedA = CountDownLatch(1)

        val remoteA = object : RemoteHost {
            override suspend fun probePlugins(): Set<HostPlugin>? = null
            override suspend fun probeDesktop(): HostDesktop = HostDesktop("yes", "Linux x86_64", "roamtty-desktop 0.9.9 proto 1")
            override suspend fun run(script: String, timeoutMs: Long, onLine: (String) -> Unit): Int {
                if ("rm -f" in script) {
                    clearScripts += script
                } else {
                    injectEntered.countDown()
                    releaseInject.await(3, TimeUnit.SECONDS)
                }
                return 0
            }
            override suspend fun runCommand(command: String, timeoutMs: Long, onLine: (String) -> Unit): Int = 0
            override suspend fun openStream(command: String): RemoteStream = PipedRemoteStream().apply {
                sendLine(helloJson())
            }
        }
        val streamB = PipedRemoteStream()
        val remoteB = object : RemoteHost {
            override suspend fun probePlugins(): Set<HostPlugin>? = null
            override suspend fun probeDesktop(): HostDesktop = HostDesktop("yes", "Linux x86_64", "roamtty-desktop 0.9.9 proto 1")
            override suspend fun run(script: String, timeoutMs: Long, onLine: (String) -> Unit): Int {
                if ("@roamtty_agy_mic" in script) onLine("%1|127.0.0.1:24714")
                return 0
            }
            override suspend fun runCommand(command: String, timeoutMs: Long, onLine: (String) -> Unit): Int = 0
            override suspend fun openStream(command: String): RemoteStream {
                streamB.sendLine(helloJson(port = 24714))
                return streamB
            }
        }
        val remotes = ArrayDeque(listOf(remoteA, remoteB))
        val readyB = CountDownLatch(1)
        val registry = VoiceRegistry(
            scope = scope,
            tmuxSessionsForHost = { emptyList() },
            onChange = {},
            connectionFactory = { host, sid, pw, pp, tmux, onReady, onEnded, onNotice, isOwner ->
                val r = remotes.removeFirst()
                val isA = (r === remoteA)
                VoiceConnection(
                    host = host, sessionId = sid, scope = scope, password = pw, passphrase = pp,
                    tmuxSessions = tmux, onReady = onReady,
                    onEnded = { c -> onEnded(c); if (isA) endedA.countDown() },
                    onNotice = onNotice,
                    isCurrentOwner = isOwner,
                    transport = fakeTransport(r),
                    engineFactory = { _, _, _, _, _, _ -> FakeAudioBackend() },
                    ownerTmuxSession = "roamtty-1",
                    shutdownGraceMs = 80L, mainDispatcher = Dispatchers.Unconfined,
                )
            },
        )
        val host = testHost("h-rapid")
        val connA = registry.start(host, "s-a", "", "", VoiceMode.LIVE, AudioRoute.SPEAKER) { _, _ ->
            onReadyCalls.incrementAndGet()
            VoiceReadyOutcome.INJECTED
        }
        assertTrue(injectEntered.await(3, TimeUnit.SECONDS))

        // Start a replacement connection B on the same host while A is mid-inject.
        registry.start(host, "s-b", "", "", VoiceMode.LIVE, AudioRoute.SPEAKER) { _, _ ->
            readyB.countDown()
            VoiceReadyOutcome.INJECTED
        }
        releaseInject.countDown()

        assertTrue(endedA.await(3, TimeUnit.SECONDS))
        assertTrue(readyB.await(3, TimeUnit.SECONDS))
        assertEquals("A must not call onReady after closing during inject", 0, onReadyCalls.get())
        assertFalse(connA.startKeySent)
        assertTrue("superseded A must not run VoiceEnvironment.clear() over B: $clearScripts", clearScripts.isEmpty())

        // closeBySession only closes owning session
        registry.closeBySession("other-session")
        assertNotNull(registry[host.id])
        registry.closeBySession("s-b")
        assertNull(registry[host.id])
        streamB.closeServerStdout(0)
        scope.cancel()
    }

    @Test fun startMicFailureFailsCleanly() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val stream = PipedRemoteStream()
        val readyLatch = CountDownLatch(1)
        val endedLatch = CountDownLatch(1)
        val remote = object : RemoteHost {
            override suspend fun probePlugins(): Set<HostPlugin>? = null
            override suspend fun probeDesktop(): HostDesktop = HostDesktop("yes", "Linux x86_64", "roamtty-desktop 0.9.9 proto 1")
            override suspend fun run(script: String, timeoutMs: Long, onLine: (String) -> Unit): Int = 0
            override suspend fun runCommand(command: String, timeoutMs: Long, onLine: (String) -> Unit): Int = 0
            override suspend fun openStream(command: String): RemoteStream {
                stream.sendLine(helloJson())
                return stream
            }
        }
        val conn = VoiceConnection(
            host = testHost(),
            sessionId = "s-micfail",
            scope = scope,
            password = "",
            passphrase = "",
            tmuxSessions = { emptyList() },
            onReady = { _, _ -> readyLatch.countDown(); VoiceReadyOutcome.INJECTED },
            onEnded = { endedLatch.countDown() },
            transport = fakeTransport(remote),
            engineFactory = { _, _, _, _, _, _ -> FakeAudioBackend(startMicOk = false) },
            shutdownGraceMs = 80L,
            mainDispatcher = Dispatchers.Unconfined,
        )
        conn.start(VoiceMode.LIVE, AudioRoute.SPEAKER)
        assertTrue(readyLatch.await(3, TimeUnit.SECONDS))

        stream.sendFrame(VoiceProtocol.MIC_START, le(9) { putInt(1); putInt(16_000); put(1) })
        assertTrue(endedLatch.await(3, TimeUnit.SECONDS))
        assertTrue("startMic returning false must fail cleanly", conn.ui.value.phase is VoiceCallPhase.Failed)
        scope.cancel()
    }

    @Test fun sshMicAudioQueueCapsAtTwentyDroppingOldestWhileKeepingReliableFrames() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val writeBlocked = CountDownLatch(1)
        val releaseWrites = CountDownLatch(1)
        val firstWriteBlocked = AtomicBoolean(false)
        val rawIn = PipedInputStream(64 * 1024)
        val rawOut = PipedOutputStream(rawIn)
        val serverToClient = PipedOutputStream()
        val clientIn = PipedInputStream(serverToClient, 64 * 1024)
        val receivedMicSeqs = CopyOnWriteArrayList<Int>()
        val receivedSpkAck = CountDownLatch(1)

        val stream = object : RemoteStream {
            override val input: InputStream = clientIn
            override val output: OutputStream = object : OutputStream() {
                override fun write(b: Int) { rawOut.write(b) }
                override fun write(b: ByteArray, off: Int, len: Int) {
                    if (firstWriteBlocked.compareAndSet(false, true)) {
                        writeBlocked.countDown()
                        releaseWrites.await(3, TimeUnit.SECONDS)
                    }
                    rawOut.write(b, off, len)
                }
                override fun flush() { rawOut.flush() }
                override fun close() { rawOut.close() }
            }
            override val errors: InputStream = ByteArrayInputStream(ByteArray(0))
            @Volatile override var closed: Boolean = false
            @Volatile override var exitStatus: Int? = null
            override fun close() {
                closed = true
                runCatching { serverToClient.close() }
                runCatching { rawOut.close() }
                runCatching { clientIn.close() }
                runCatching { rawIn.close() }
            }
        }
        val serverRx = Thread {
            try {
                while (true) {
                    val f = DesktopProtocol.read(rawIn) ?: break
                    when (f.type) {
                        VoiceProtocol.MIC_AUDIO -> {
                            val seq = ByteBuffer.wrap(f.payload, 4, 2).order(ByteOrder.LITTLE_ENDIAN).short.toInt()
                            receivedMicSeqs += seq
                        }
                        VoiceProtocol.SPK_ACK -> receivedSpkAck.countDown()
                    }
                }
            } catch (_: Exception) {
            }
        }.apply { isDaemon = true; start() }

        var capturedOnMicChunk: ((Long, ByteArray, Int, Int) -> Unit)? = null
        val readyLatch = CountDownLatch(1)
        val remote = object : RemoteHost {
            override suspend fun probePlugins(): Set<HostPlugin>? = null
            override suspend fun probeDesktop(): HostDesktop = HostDesktop("yes", "Linux x86_64", "roamtty-desktop 0.9.9 proto 1")
            override suspend fun run(script: String, timeoutMs: Long, onLine: (String) -> Unit): Int = 0
            override suspend fun runCommand(command: String, timeoutMs: Long, onLine: (String) -> Unit): Int = 0
            override suspend fun openStream(command: String): RemoteStream {
                serverToClient.write("${helloJson()}\n".toByteArray(Charsets.UTF_8))
                serverToClient.flush()
                return stream
            }
        }
        val conn = VoiceConnection(
            host = testHost(),
            sessionId = "s-cap",
            scope = scope,
            password = "",
            passphrase = "",
            tmuxSessions = { emptyList() },
            onReady = { _, _ -> readyLatch.countDown(); VoiceReadyOutcome.INJECTED },
            onEnded = {},
            transport = fakeTransport(remote),
            engineFactory = { onMicChunk, _, _, _, _, _ ->
                capturedOnMicChunk = onMicChunk
                FakeAudioBackend()
            },
            shutdownGraceMs = 80L,
            mainDispatcher = Dispatchers.Unconfined,
        )
        conn.start(VoiceMode.LIVE, AudioRoute.SPEAKER)
        assertTrue(readyLatch.await(3, TimeUnit.SECONDS))

        serverToClient.write(DesktopProtocol.frame(VoiceProtocol.MIC_START, le(9) { putInt(1); putInt(16_000); put(1) }))
        serverToClient.flush()
        withTimeout(3_000) { conn.ui.first { it.activeMicStreamId == 1L } }

        // First chunk blocks the writer so subsequent chunks queue up.
        fun pcmWithSeq(seq: Int): ByteArray = ByteArray(VoiceProtocol.MIC_FRAME_CHUNK_BYTES).also {
            ByteBuffer.wrap(it).order(ByteOrder.LITTLE_ENDIAN).putShort(0, seq.toShort())
        }
        capturedOnMicChunk!!.invoke(1L, pcmWithSeq(0), 0, VoiceProtocol.MIC_FRAME_CHUNK_BYTES)
        assertTrue(writeBlocked.await(3, TimeUnit.SECONDS))

        // Enqueue 35 mic chunks + 1 reliable SPK_START->SPK_ACK while writer is blocked.
        for (i in 1..35) {
            capturedOnMicChunk!!.invoke(1L, pcmWithSeq(i), 0, VoiceProtocol.MIC_FRAME_CHUNK_BYTES)
        }
        assertTrue("queued mic frames must stay capped at ${VoiceConnection.MIC_SSH_CAP}, got ${conn.currentSshQueued}",
            conn.currentSshQueued <= VoiceConnection.MIC_SSH_CAP)

        // Trigger a reliable SPK_ACK while mic queue is full.
        serverToClient.write(DesktopProtocol.frame(VoiceProtocol.SPK_START, le(9) { putInt(9); putInt(24_000); put(1) }))
        serverToClient.flush()
        delay(30)
        releaseWrites.countDown()

        assertTrue("reliable SPK_ACK must never be dropped", receivedSpkAck.await(3, TimeUnit.SECONDS))
        delay(50)
        // Oldest mic chunks (1..15) were dropped; newest chunk (35) survived.
        assertTrue("newest mic frame 35 must arrive: $receivedMicSeqs", 35 in receivedMicSeqs)
        assertFalse("oldest overflowed mic frame 1 must be dropped: $receivedMicSeqs", 1 in receivedMicSeqs)

        conn.hangup()
        delay(120)
        stream.close()
        serverRx.join(1000)
        scope.cancel()
    }

    @Test fun switchingSessionWithoutHangupReleasesPreviousBluetoothAudioBeforeNewBeginSession() = runBlocking {
        val events = Collections.synchronizedList(mutableListOf<String>())
        val stream1 = PipedRemoteStream(events)
        val stream2 = PipedRemoteStream(events)
        val ready1 = CountDownLatch(1)
        val ready2 = CountDownLatch(1)
        val ended1 = CountDownLatch(1)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

        val audio1 = FakeAudioBackend(events = events, bluetoothAvailable = true, label = "audio1")
        val audio2 = FakeAudioBackend(events = events, bluetoothAvailable = true, label = "audio2")

        // Server 1 closes stdout promptly on shutdown, while Server 2 takes realistic SSH login time (~40ms).
        val eof1 = Thread {
            if (stream1.shutdownReceived.await(3, TimeUnit.SECONDS)) {
                stream1.closeServerStdout(0)
            }
        }.apply { isDaemon = true; start() }

        val remote1 = object : RemoteHost {
            override suspend fun probePlugins(): Set<HostPlugin>? = null
            override suspend fun probeDesktop(): HostDesktop = HostDesktop("yes", "Linux x86_64", "roamtty-desktop 0.9.9 proto 1")
            override suspend fun run(script: String, timeoutMs: Long, onLine: (String) -> Unit): Int = 0
            override suspend fun runCommand(command: String, timeoutMs: Long, onLine: (String) -> Unit): Int = 0
            override suspend fun openStream(command: String): RemoteStream {
                stream1.sendLine(helloJson(session = "sess-1"))
                return stream1
            }
        }
        val remote2 = object : RemoteHost {
            override suspend fun probePlugins(): Set<HostPlugin>? = null
            override suspend fun probeDesktop(): HostDesktop {
                delay(40)
                return HostDesktop("yes", "Linux x86_64", "roamtty-desktop 0.9.9 proto 1")
            }
            override suspend fun run(script: String, timeoutMs: Long, onLine: (String) -> Unit): Int = 0
            override suspend fun runCommand(command: String, timeoutMs: Long, onLine: (String) -> Unit): Int = 0
            override suspend fun openStream(command: String): RemoteStream {
                stream2.sendLine(helloJson(session = "sess-2"))
                return stream2
            }
        }
        val pairs = ArrayDeque(listOf(remote1 to audio1, remote2 to audio2))
        val registry = VoiceRegistry(
            scope = scope,
            tmuxSessionsForHost = { emptyList() },
            onChange = {},
            connectionFactory = { host, sid, pw, pp, tmux, onReady, onEnded, onNotice, isOwner ->
                val (r, a) = pairs.removeFirst()
                val isFirst = (a === audio1)
                VoiceConnection(
                    host = host, sessionId = sid, scope = scope, password = pw, passphrase = pp,
                    tmuxSessions = tmux, onReady = onReady,
                    onEnded = { c -> onEnded(c); if (isFirst) ended1.countDown() },
                    onNotice = onNotice,
                    isCurrentOwner = isOwner,
                    transport = fakeTransport(r),
                    engineFactory = { _, _, _, _, _, _ -> a },
                    shutdownGraceMs = 200L, mainDispatcher = Dispatchers.Unconfined,
                )
            },
        )
        val host = testHost("host-bt")
        registry.start(host, "session-1", "", "", VoiceMode.LIVE, AudioRoute.BLUETOOTH) { _, _ ->
            ready1.countDown()
            VoiceReadyOutcome.INJECTED
        }
        assertTrue(ready1.await(3, TimeUnit.SECONDS))

        // Switch directly to session 2 and dial on Bluetooth without hanging up session 1.
        val conn2 = registry.start(host, "session-2", "", "", VoiceMode.LIVE, AudioRoute.BLUETOOTH) { _, _ ->
            ready2.countDown()
            VoiceReadyOutcome.INJECTED
        }
        assertTrue("session 1 must terminate", ended1.await(3, TimeUnit.SECONDS))
        assertTrue("session 2 must connect", ready2.await(3, TimeUnit.SECONDS))
        eof1.join(1000)

        assertTrue("session 1 must be silenced immediately on handover", audio1.silenced.get())
        assertEquals(AudioRoute.BLUETOOTH, conn2.ui.value.audioRoute)
        assertEquals(listOf(AudioRoute.BLUETOOTH), audio2.beginRoutes.toList())
        val release1Idx = events.indexOf("audio1.release")
        val begin2Idx = events.indexOf("audio2.beginSession:BLUETOOTH")
        assertTrue("audio1 must finish release before audio2 begins Bluetooth session: $events",
            release1Idx >= 0 && begin2Idx > release1Idx)

        conn2.hangup()
        stream2.closeServerStdout(0)
        scope.cancel()
    }

    @Test fun startingVoiceOnAnotherHostSupersedesPreviousCallAcrossHosts() = runBlocking {
        val stream1 = PipedRemoteStream()
        val stream2 = PipedRemoteStream()
        val ready1 = CountDownLatch(1)
        val ready2 = CountDownLatch(1)
        val ended1 = CountDownLatch(1)
        val clearedHost1 = AtomicBoolean(false)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

        val eof1 = Thread {
            if (stream1.shutdownReceived.await(3, TimeUnit.SECONDS)) {
                stream1.closeServerStdout(0)
            }
        }.apply { isDaemon = true; start() }

        val remote1 = object : RemoteHost {
            override suspend fun probePlugins(): Set<HostPlugin>? = null
            override suspend fun probeDesktop(): HostDesktop = HostDesktop("yes", "Linux x86_64", "roamtty-desktop 0.9.9 proto 1")
            override suspend fun run(script: String, timeoutMs: Long, onLine: (String) -> Unit): Int {
                if ("rm -f" in script) clearedHost1.set(true)
                return 0
            }
            override suspend fun runCommand(command: String, timeoutMs: Long, onLine: (String) -> Unit): Int = 0
            override suspend fun openStream(command: String): RemoteStream {
                stream1.sendLine(helloJson(session = "sess-h1"))
                return stream1
            }
        }
        val remote2 = object : RemoteHost {
            override suspend fun probePlugins(): Set<HostPlugin>? = null
            override suspend fun probeDesktop(): HostDesktop = HostDesktop("yes", "Linux x86_64", "roamtty-desktop 0.9.9 proto 1")
            override suspend fun run(script: String, timeoutMs: Long, onLine: (String) -> Unit): Int = 0
            override suspend fun runCommand(command: String, timeoutMs: Long, onLine: (String) -> Unit): Int = 0
            override suspend fun openStream(command: String): RemoteStream {
                stream2.sendLine(helloJson(session = "sess-h2"))
                return stream2
            }
        }
        val remotes = ArrayDeque(listOf(remote1, remote2))
        val registry = VoiceRegistry(
            scope = scope,
            tmuxSessionsForHost = { emptyList() },
            onChange = {},
            connectionFactory = { host, sid, pw, pp, tmux, onReady, onEnded, onNotice, isOwner ->
                val r = remotes.removeFirst()
                val isFirst = (r === remote1)
                VoiceConnection(
                    host = host, sessionId = sid, scope = scope, password = pw, passphrase = pp,
                    tmuxSessions = tmux, onReady = onReady,
                    onEnded = { c -> onEnded(c); if (isFirst) ended1.countDown() },
                    onNotice = onNotice,
                    isCurrentOwner = isOwner,
                    transport = fakeTransport(r),
                    engineFactory = { _, _, _, _, _, _ -> FakeAudioBackend(bluetoothAvailable = true) },
                    shutdownGraceMs = 200L, mainDispatcher = Dispatchers.Unconfined,
                )
            },
        )
        registry.start(testHost("host-1"), "s-1", "", "", VoiceMode.LIVE, AudioRoute.BLUETOOTH) { _, _ ->
            ready1.countDown()
            VoiceReadyOutcome.INJECTED
        }
        assertTrue(ready1.await(3, TimeUnit.SECONDS))
        assertNotNull(registry["host-1"])

        // Starting a call on host-2 must hang up host-1 so two calls never fight over Android audio.
        val conn2 = registry.start(testHost("host-2").copy(address = "127.0.0.2"), "s-2", "", "", VoiceMode.LIVE, AudioRoute.BLUETOOTH) { _, _ ->
            ready2.countDown()
            VoiceReadyOutcome.INJECTED
        }
        assertNull("host-1 must be superseded immediately", registry["host-1"])
        assertSame(conn2, registry["host-2"])
        assertTrue("host-1 call must shut down cleanly", ended1.await(3, TimeUnit.SECONDS))
        assertTrue("host-2 call must connect", ready2.await(3, TimeUnit.SECONDS))
        assertTrue("superseded host-1 must still clear its own VoiceEnvironment", clearedHost1.get())
        eof1.join(1000)

        conn2.hangup()
        stream2.closeServerStdout(0)
        scope.cancel()
    }

    @Test fun routeChangedWhileConnectingAppliesLatestRouteAtBeginSession() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val probeEntered = CountDownLatch(1)
        val releaseProbe = CountDownLatch(1)
        val readyLatch = CountDownLatch(1)
        val stream = PipedRemoteStream()
        val audio = FakeAudioBackend(bluetoothAvailable = true)

        val remote = object : RemoteHost {
            override suspend fun probePlugins(): Set<HostPlugin>? = null
            override suspend fun probeDesktop(): HostDesktop {
                probeEntered.countDown()
                releaseProbe.await(3, TimeUnit.SECONDS)
                return HostDesktop("yes", "Linux x86_64", "roamtty-desktop 0.9.9 proto 1")
            }
            override suspend fun run(script: String, timeoutMs: Long, onLine: (String) -> Unit): Int = 0
            override suspend fun runCommand(command: String, timeoutMs: Long, onLine: (String) -> Unit): Int = 0
            override suspend fun openStream(command: String): RemoteStream {
                stream.sendLine(helloJson())
                return stream
            }
        }
        val conn = VoiceConnection(
            host = testHost(),
            sessionId = "s-route",
            scope = scope,
            password = "",
            passphrase = "",
            tmuxSessions = { emptyList() },
            onReady = { _, _ -> readyLatch.countDown(); VoiceReadyOutcome.INJECTED },
            onEnded = {},
            transport = fakeTransport(remote),
            engineFactory = { _, _, _, _, _, _ -> audio },
            shutdownGraceMs = 80L,
            mainDispatcher = Dispatchers.Unconfined,
        )
        conn.start(VoiceMode.LIVE, AudioRoute.BLUETOOTH)
        assertTrue(probeEntered.await(3, TimeUnit.SECONDS))
        // User cycles route from Bluetooth -> Speaker while still connecting.
        assertEquals(AudioRoute.SPEAKER, conn.cycleAudioRoute())
        assertTrue("beginSession must wait until stream is ready", audio.beginRoutes.isEmpty())
        releaseProbe.countDown()
        assertTrue(readyLatch.await(3, TimeUnit.SECONDS))
        assertEquals(listOf(AudioRoute.SPEAKER), audio.beginRoutes.toList())

        conn.hangup()
        stream.closeServerStdout(0)
        scope.cancel()
    }

    @Test fun remoteHangUpAutoEndsLiveCallAndEmitsCallEndedNotice() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val stream = PipedRemoteStream()
        val readyLatch = CountDownLatch(1)
        val endedLatch = CountDownLatch(1)
        val noticeLatch = CountDownLatch(1)
        val notices = CopyOnWriteArrayList<VoiceNotice>()
        val failures = CopyOnWriteArrayList<VoiceFailure>()
        val audio = FakeAudioBackend()

        val eofResponder = Thread {
            if (stream.shutdownReceived.await(3, TimeUnit.SECONDS)) {
                stream.closeServerStdout(0)
            }
        }.apply { isDaemon = true; start() }

        val remote = object : RemoteHost {
            override suspend fun probePlugins(): Set<HostPlugin>? = null
            override suspend fun probeDesktop(): HostDesktop = HostDesktop("yes", "Linux x86_64", "roamtty-desktop 0.9.9 proto 1")
            override suspend fun run(script: String, timeoutMs: Long, onLine: (String) -> Unit): Int = 0
            override suspend fun runCommand(command: String, timeoutMs: Long, onLine: (String) -> Unit): Int = 0
            override suspend fun openStream(command: String): RemoteStream {
                stream.sendLine(helloJson())
                return stream
            }
        }
        val registry = VoiceRegistry(
            scope = scope,
            tmuxSessionsForHost = { emptyList() },
            onChange = {},
            connectionFactory = { host, sid, pw, pp, tmux, onReady, onEnded, onNotice, isOwner ->
                VoiceConnection(
                    host = host, sessionId = sid, scope = scope, password = pw, passphrase = pp,
                    tmuxSessions = tmux, onReady = onReady,
                    onEnded = { c -> onEnded(c); endedLatch.countDown() },
                    onNotice = onNotice, isCurrentOwner = isOwner,
                    transport = fakeTransport(remote),
                    engineFactory = { _, _, _, _, _, _ -> audio },
                    shutdownGraceMs = 80L,
                    remoteEndGraceMs = 40L,
                    noStreamHintDelayMs = 0L,
                    mainDispatcher = Dispatchers.Unconfined,
                )
            },
        )
        val noticeCollector = launch(Dispatchers.Unconfined) {
            registry.notices.collect { notices += it; noticeLatch.countDown() }
        }
        val failureCollector = launch(Dispatchers.Unconfined) {
            registry.failures.collect { failures += it }
        }

        val conn = registry.start(testHost("h-hangup"), "s-hangup", "", "", VoiceMode.LIVE, AudioRoute.SPEAKER) { _, _ ->
            readyLatch.countDown()
            VoiceReadyOutcome.INJECTED
        }
        assertTrue(readyLatch.await(3, TimeUnit.SECONDS))

        // Simulate active live call: agy opens speaker + mic, speaks farewell, then executes hang_up tool.
        stream.sendFrame(VoiceProtocol.SPK_START, le(9) { putInt(1); putInt(24_000); put(1) })
        stream.sendFrame(VoiceProtocol.MIC_START, le(9) { putInt(2); putInt(16_000); put(1) })
        stream.sendFrame(VoiceProtocol.SPK_AUDIO, le(8) { putInt(1); put(1); put(2); put(3); put(4) })
        stream.sendFrame(VoiceProtocol.MIC_STOP, le(4) { putInt(2) })
        stream.sendFrame(VoiceProtocol.SPK_STOP, le(4) { putInt(1) })

        assertTrue("remote hang_up must shut down voice daemon", stream.shutdownReceived.await(3, TimeUnit.SECONDS))
        assertTrue("connection must end automatically", endedLatch.await(3, TimeUnit.SECONDS))
        assertTrue("call ended notice must be emitted", noticeLatch.await(3, TimeUnit.SECONDS))
        eofResponder.join(1000)

        assertEquals(VoiceCallPhase.Idle, conn.ui.value.phase)
        assertFalse(conn.active)
        assertNull("ended connection must be removed from registry", registry["h-hangup"])
        assertTrue(audio.released.get())
        assertEquals(listOf("通话已结束"), notices.map { it.message })
        assertTrue("clean remote end must not emit failure: $failures", failures.isEmpty())

        noticeCollector.cancel()
        failureCollector.cancel()
        scope.cancel()
    }

    @Test fun streamReopenedWithinGraceCancelsRemoteAutoEndAndEarlyAbortEmitsWarning() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val stream = PipedRemoteStream()
        val readyLatch = CountDownLatch(1)
        val endedLatch = CountDownLatch(1)
        val notices = CopyOnWriteArrayList<String>()
        var fakeNow = 10_000L

        val eofResponder = Thread {
            if (stream.shutdownReceived.await(3, TimeUnit.SECONDS)) {
                stream.closeServerStdout(0)
            }
        }.apply { isDaemon = true; start() }

        val remote = object : RemoteHost {
            override suspend fun probePlugins(): Set<HostPlugin>? = null
            override suspend fun probeDesktop(): HostDesktop = HostDesktop("yes", "Linux x86_64", "roamtty-desktop 0.9.9 proto 1")
            override suspend fun run(script: String, timeoutMs: Long, onLine: (String) -> Unit): Int = 0
            override suspend fun runCommand(command: String, timeoutMs: Long, onLine: (String) -> Unit): Int = 0
            override suspend fun openStream(command: String): RemoteStream {
                stream.sendLine(helloJson())
                return stream
            }
        }
        val conn = VoiceConnection(
            host = testHost(),
            sessionId = "s-reopen",
            scope = scope,
            password = "",
            passphrase = "",
            tmuxSessions = { emptyList() },
            onReady = { _, _ -> readyLatch.countDown(); VoiceReadyOutcome.INJECTED },
            onEnded = { endedLatch.countDown() },
            onNotice = { notices += it },
            transport = fakeTransport(remote),
            engineFactory = { _, _, _, _, _, _ -> FakeAudioBackend() },
            shutdownGraceMs = 80L,
            remoteEndGraceMs = 150L,
            noStreamHintDelayMs = 0L,
            clockMs = { fakeNow },
            mainDispatcher = Dispatchers.Unconfined,
        )
        conn.start(VoiceMode.LIVE, AudioRoute.SPEAKER)
        assertTrue(readyLatch.await(3, TimeUnit.SECONDS))

        // Open and immediately close mic, then reopen within the 150ms grace window -> call must stay alive.
        stream.sendFrame(VoiceProtocol.MIC_START, le(9) { putInt(1); putInt(16_000); put(1) })
        fakeNow += 500L
        stream.sendFrame(VoiceProtocol.MIC_STOP, le(4) { putInt(1) })
        delay(40)
        stream.sendFrame(VoiceProtocol.MIC_START, le(9) { putInt(2); putInt(16_000); put(1) })
        delay(220)
        assertTrue("reopening stream within grace window must cancel auto-end", conn.active)
        assertTrue(notices.isEmpty())

        // Now close stream 2 still within 5s with zero speaker audio -> early abort notice + auto-end.
        fakeNow += 500L
        stream.sendFrame(VoiceProtocol.MIC_STOP, le(4) { putInt(2) })
        assertTrue(endedLatch.await(3, TimeUnit.SECONDS))
        eofResponder.join(1000)

        assertEquals(VoiceCallPhase.Idle, conn.ui.value.phase)
        assertEquals(listOf("agy 语音已中断，请查看终端输出"), notices.toList())
        scope.cancel()
    }

    @Test fun noStreamHintNotifiesWithoutEndingCall() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val stream = PipedRemoteStream()
        val readyLatch = CountDownLatch(1)
        val hintLatch = CountDownLatch(1)
        val notices = CopyOnWriteArrayList<String>()

        val remote = object : RemoteHost {
            override suspend fun probePlugins(): Set<HostPlugin>? = null
            override suspend fun probeDesktop(): HostDesktop = HostDesktop("yes", "Linux x86_64", "roamtty-desktop 0.9.9 proto 1")
            override suspend fun run(script: String, timeoutMs: Long, onLine: (String) -> Unit): Int = 0
            override suspend fun runCommand(command: String, timeoutMs: Long, onLine: (String) -> Unit): Int = 0
            override suspend fun openStream(command: String): RemoteStream {
                stream.sendLine(helloJson())
                return stream
            }
        }
        val conn = VoiceConnection(
            host = testHost(),
            sessionId = "s-nostream",
            scope = scope,
            password = "",
            passphrase = "",
            tmuxSessions = { emptyList() },
            onReady = { _, _ -> readyLatch.countDown(); VoiceReadyOutcome.INJECTED },
            onEnded = {},
            onNotice = { notices += it; hintLatch.countDown() },
            transport = fakeTransport(remote),
            engineFactory = { _, _, _, _, _, _ -> FakeAudioBackend() },
            shutdownGraceMs = 80L,
            remoteEndGraceMs = 80L,
            noStreamHintDelayMs = 80L,
            mainDispatcher = Dispatchers.Unconfined,
        )
        conn.start(VoiceMode.LIVE, AudioRoute.SPEAKER)
        assertTrue(readyLatch.await(3, TimeUnit.SECONDS))
        assertTrue("no-stream hint must fire when agy opens no stream", hintLatch.await(3, TimeUnit.SECONDS))
        assertTrue("no-stream hint must be non-destructive", conn.active)
        assertEquals(listOf("未检测到 agy 语音流，请查看终端状态"), notices.toList())

        conn.hangup()
        stream.closeServerStdout(0)
        scope.cancel()
    }

    @Test fun opusNegotiationSendsConfigStreamsMicOpusAndRoutesSpkOpus() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val stream = PipedRemoteStream()
        val readyLatch = CountDownLatch(1)
        val audio = FakeAudioBackend().apply {
            mockStats = VoiceStats(streamId = 2L, lossPermille = 50, jitterMs = 20, bufferMs = 40, maxBurstLoss = 1)
        }
        var capturedOnMic: ((Long, ByteArray, Int, Int) -> Unit)? = null

        val remote = object : RemoteHost {
            override suspend fun probePlugins(): Set<HostPlugin>? = null
            override suspend fun probeDesktop(): HostDesktop = HostDesktop("yes", "Linux x86_64", "roamtty-desktop 0.9.9 proto 1")
            override suspend fun run(script: String, timeoutMs: Long, onLine: (String) -> Unit): Int = 0
            override suspend fun runCommand(command: String, timeoutMs: Long, onLine: (String) -> Unit): Int = 0
            override suspend fun openStream(command: String): RemoteStream {
                stream.sendLine("""{"proto":1,"ver":"0.9.9","os":"linux","mode":"voice","mic_port":24713,"session":"sess-opus","resume_token":"tok","codecs":["opus","pcm16"]}""")
                return stream
            }
        }
        val conn = VoiceConnection(
            host = testHost(),
            sessionId = "s-opus",
            scope = scope,
            password = "",
            passphrase = "",
            tmuxSessions = { emptyList() },
            onReady = { _, _ -> readyLatch.countDown(); VoiceReadyOutcome.INJECTED },
            onEnded = {},
            transport = fakeTransport(remote),
            engineFactory = { onMic, _, _, _, _, _ -> capturedOnMic = onMic; audio },
            shutdownGraceMs = 80L,
            mainDispatcher = Dispatchers.Unconfined,
        )
        conn.start(VoiceMode.LIVE, AudioRoute.SPEAKER)
        assertTrue(readyLatch.await(3, TimeUnit.SECONDS))

        // Must negotiate voice_codec=opus.
        val cfgDeadline = System.currentTimeMillis() + 2_000L
        while (System.currentTimeMillis() < cfgDeadline &&
            stream.receivedFrames.none { it.type == DesktopProtocol.CONFIG && String(it.payload).contains("\"voice_codec\":\"opus\"") }
        ) { delay(20) }
        assertTrue(
            "expected CONFIG voice_codec=opus",
            stream.receivedFrames.any { it.type == DesktopProtocol.CONFIG && String(it.payload).contains("\"voice_codec\":\"opus\"") },
        )

        stream.sendFrame(VoiceProtocol.MIC_START, le(9) { putInt(1); putInt(16_000); put(1) })
        stream.sendFrame(VoiceProtocol.SPK_START, le(9) { putInt(2); putInt(24_000); put(1) })
        delay(50)

        // Feed severe uplink stats so RED escalates, then send two 20 ms 16 kHz speech frames.
        val badStats = VoiceStats(streamId = 1L, lossPermille = 200, jitterMs = 55, bufferMs = 80, maxBurstLoss = 3)
        stream.sendFrame(VoiceProtocol.VOICE_STATS_S2C, VoiceProtocol.encodeVoiceStats(badStats))
        delay(40)

        val speech = ShortArray(320) { i -> (kotlin.math.sin(i / 16_000.0 * 440.0 * 2.0 * Math.PI) * 14_000.0).toInt().toShort() }
        val pcmBytes = VoiceOpusMath.shortsToBytes(speech)
        capturedOnMic!!.invoke(1L, pcmBytes, 0, pcmBytes.size)
        capturedOnMic!!.invoke(1L, pcmBytes, 0, pcmBytes.size)

        val micDeadline = System.currentTimeMillis() + 2_000L
        while (System.currentTimeMillis() < micDeadline &&
            stream.receivedFrames.count { it.type == VoiceProtocol.MIC_OPUS } < 2
        ) { delay(20) }
        val micOpus = stream.receivedFrames.filter { it.type == VoiceProtocol.MIC_OPUS }
        assertTrue("expected >= 2 MIC_OPUS frames", micOpus.size >= 2)
        assertTrue("must not emit legacy MIC_AUDIO in opus mode", stream.receivedFrames.none { it.type == VoiceProtocol.MIC_AUDIO })
        val secondPkt = VoiceProtocol.decodeVoiceOpus(micOpus[1].payload)!!
        assertTrue("high loss must attach RED to MIC_OPUS", secondPkt.red.isNotEmpty())

        // SPK_OPUS routes to audio.writeSpeakerOpus and ticker emits VOICE_STATS_C2S.
        val spkPkt = VoiceOpusPacket(streamId = 2L, seq = 1, tsSamples = 480, flags = VoiceProtocol.VOICE_FLAG_SPEECH, red = emptyList(), primary = byteArrayOf(1, 2, 3))
        stream.sendFrame(VoiceProtocol.SPK_OPUS, VoiceProtocol.encodeVoiceOpus(spkPkt))
        val spkDeadline = System.currentTimeMillis() + 2_000L
        while (System.currentTimeMillis() < spkDeadline &&
            (audio.spkOpusPackets.isEmpty() || stream.receivedFrames.none { it.type == VoiceProtocol.VOICE_STATS_C2S })
        ) { delay(25) }
        assertEquals(1, audio.spkOpusPackets.size)
        assertEquals(1, audio.spkOpusPackets[0].seq)
        assertTrue("expected periodic VOICE_STATS_C2S", stream.receivedFrames.any { it.type == VoiceProtocol.VOICE_STATS_C2S })

        conn.hangup()
        stream.closeServerStdout(0)
        scope.cancel()
    }

    @Test fun codexBackendResolvesThreadSkipsAntigravityMicAndReusesOpusPipeline() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val stream = PipedRemoteStream()
        val readyLatch = CountDownLatch(1)
        val audio = FakeAudioBackend()
        val runScripts = CopyOnWriteArrayList<String>()
        var openedCommand = ""

        val remote = object : RemoteHost {
            override suspend fun probePlugins(): Set<HostPlugin>? = null
            override suspend fun probeDesktop(): HostDesktop = HostDesktop("no", "Darwin arm64", "roamtty-desktop 0.9.9 proto 1")
            override suspend fun run(script: String, timeoutMs: Long, onLine: (String) -> Unit): Int {
                runScripts += script
                if ("codex current '%1'" in script) {
                    onLine(CODEX_THREAD)
                } else if ("@roamtty_session" in script) {
                    onLine("%1|old-thread|old-thread|/Users/v/work/app")
                } else if ("#{pane_id}" in script) onLine("%1")
                return 0
            }
            override suspend fun runCommand(command: String, timeoutMs: Long, onLine: (String) -> Unit): Int = 0
            override suspend fun openStream(command: String): RemoteStream {
                openedCommand = command
                stream.sendLine("""{"proto":1,"ver":"0.9.9","os":"macos","mode":"voice","mic_port":0,"session":"sess-codex","resume_token":"tok-c","codecs":["opus","pcm16"]}""")
                return stream
            }
        }
        val conn = VoiceConnection(
            host = testHost(),
            sessionId = "s-codex",
            scope = scope,
            password = "",
            passphrase = "",
            tmuxSessions = { listOf("roamtty-1") },
            onReady = { _, port ->
                assertEquals(0, port)
                readyLatch.countDown()
                VoiceReadyOutcome.INJECTED
            },
            onEnded = {},
            transport = fakeTransport(remote),
            engineFactory = { _, _, _, _, _, _ -> audio },
            shutdownGraceMs = 80L,
            mainDispatcher = Dispatchers.Unconfined,
            backend = VoiceBackend.CODEX,
            ownerTmuxSession = "roamtty-1",
        )
        conn.start(VoiceMode.LIVE, AudioRoute.SPEAKER) { error("A proven active pane needs no terminal input") }
        assertTrue(readyLatch.await(3, TimeUnit.SECONDS))
        assertTrue("expected --backend codex in $openedCommand", "--backend codex" in openedCommand)
        assertTrue("expected --codex-thread in $openedCommand", "--codex-thread $CODEX_THREAD" in openedCommand)
        assertTrue("expected --codex-cwd in $openedCommand", "--codex-cwd '/Users/v/work/app'" in openedCommand)
        assertFalse("codex must not pass --port: $openedCommand", "--port" in openedCommand)
        assertNull("codex must not expose an active ANTIGRAVITY_MIC port", conn.micPort)
        assertTrue("codex must never inject ANTIGRAVITY_MIC", runScripts.none { "ANTIGRAVITY_MIC" in it || "voice-mic" in it })

        conn.hangup()
        assertTrue(stream.shutdownReceived.await(2, TimeUnit.SECONDS))
        stream.closeServerStdout(0)
        delay(80)
        assertTrue("codex hangup must never clear ANTIGRAVITY_MIC", runScripts.none { "ANTIGRAVITY_MIC" in it || "voice-mic" in it })
        scope.cancel()
    }

    @Test fun codexBackendUpgradesWhenLegacyPluginIgnoresBackendFlagAndReturnsNonZeroMicPort() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val firstStream = PipedRemoteStream()
        val secondStream = PipedRemoteStream()
        val readyLatch = CountDownLatch(1)
        val installCount = AtomicInteger(0)
        var openCount = 0

        val remote = object : RemoteHost {
            override suspend fun probePlugins(): Set<HostPlugin>? = null
            override suspend fun probeDesktop(): HostDesktop = HostDesktop("no", "Darwin arm64", "roamtty-desktop 0.9.9 proto 1")
            override suspend fun run(script: String, timeoutMs: Long, onLine: (String) -> Unit): Int = 0
            override suspend fun runCommand(command: String, timeoutMs: Long, onLine: (String) -> Unit): Int = 0
            override suspend fun openStream(command: String): RemoteStream = if (openCount++ == 0) {
                firstStream.sendLine("""{"proto":1,"ver":"0.9.9","os":"macos","mode":"voice","mic_port":24713,"session":"old","resume_token":"t","codecs":["opus"]}""")
                firstStream
            } else {
                secondStream.sendLine("""{"proto":1,"ver":"0.9.9","os":"macos","mode":"voice","mic_port":0,"session":"new","resume_token":"t","codecs":["opus"]}""")
                secondStream
            }
        }
        val conn = VoiceConnection(
            host = testHost(),
            sessionId = "s-codex-upgrade",
            scope = scope,
            password = "",
            passphrase = "",
            tmuxSessions = { emptyList() },
            onReady = { _, port ->
                assertEquals(0, port)
                readyLatch.countDown()
                VoiceReadyOutcome.INJECTED
            },
            onEnded = {},
            transport = fakeTransport(remote, onInstall = { installCount.incrementAndGet(); null }),
            engineFactory = { _, _, _, _, _, _ -> FakeAudioBackend() },
            shutdownGraceMs = 80L,
            mainDispatcher = Dispatchers.Unconfined,
            backend = VoiceBackend.CODEX,
        )
        conn.start(VoiceMode.LIVE, AudioRoute.SPEAKER) { CODEX_THREAD }
        assertTrue(readyLatch.await(3, TimeUnit.SECONDS))
        assertEquals(1, installCount.get())
        assertEquals(2, openCount)
        conn.hangup()
        secondStream.closeServerStdout(0)
        scope.cancel()
    }

    @Test fun closingBlockedSshWritesReleasesAudioAndForcesTransportClose() = runBlocking {
        val blocked = CountDownLatch(1)
        val written = CountDownLatch(1)
        val stream = PipedRemoteStream(beforeWrite = { blocked.countDown(); written.await() }, onClose = { written.countDown() })
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val audio = FakeAudioBackend()
        val remote = object : LocalVoiceHost() {
            override suspend fun openStream(command: String) = stream.apply { sendLine(helloJson()) }
        }
        val conn = VoiceConnection(testHost(), "blocked", scope, "", "", { emptyList() },
            { _, _ -> VoiceReadyOutcome.INJECTED }, {}, transport = fakeTransport(remote),
            engineFactory = { _, _, _, _, _, _ -> audio }, shutdownGraceMs = 80, mainDispatcher = Dispatchers.Unconfined)
        try {
            conn.start(VoiceMode.LIVE, AudioRoute.SPEAKER)
            assertTrue(blocked.await(3, TimeUnit.SECONDS))
            conn.hangup()
            withTimeout(1000) { while (!stream.closed || !audio.released.get()) delay(10) }
        } finally {
            written.countDown()
            stream.close()
            scope.cancel()
        }
    }

    @Test fun codexWithoutOwnerBindingCannotSelectAnotherLoadedConversation() = runBlocking {
        var opened = false
        val ended = CountDownLatch(1)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val remote = object : LocalVoiceHost() {
            override suspend fun run(script: String, timeoutMs: Long, onLine: (String) -> Unit): Int {
                onLine("%3|$CODEX_THREAD||/shared-dir")
                return 0
            }
            override suspend fun openStream(command: String): RemoteStream? { opened = true; return null }
        }
        val conn = VoiceConnection(testHost(), "unbound", scope, "", "", { emptyList() }, { _, _ -> error("unexpected ready") },
            { ended.countDown() }, transport = fakeTransport(remote), engineFactory = { _, _, _, _, _, _ -> FakeAudioBackend() },
            mainDispatcher = Dispatchers.Unconfined, backend = VoiceBackend.CODEX, ownerTmuxSession = "term1")
        conn.start(VoiceMode.LIVE, AudioRoute.EARPIECE)
        assertTrue(ended.await(3, TimeUnit.SECONDS))
        assertFalse(opened)
        assertTrue((conn.ui.value.phase as VoiceCallPhase.Failed).message.contains("/status"))
        scope.cancel()
    }

    @Test fun manualCodexStatusCannotBindAfterThePaneSwitchesThreads() = runBlocking {
        val other = "11111111-abcd-4321-abcd-123456789012"
        val currentReads = AtomicInteger()
        val ended = CountDownLatch(1)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val remote = object : LocalVoiceHost() {
            override suspend fun run(script: String, timeoutMs: Long, onLine: (String) -> Unit): Int {
                when {
                    "codex current" in script -> if (currentReads.incrementAndGet() == 1) return 1 else onLine(other)
                    "@roamtty_session" in script -> onLine("%3|||/shared")
                    "#{pane_id}" in script -> onLine("%3")
                    "codex bind" in script -> error("The user changed threads before binding")
                }
                return 0
            }
            override suspend fun openStream(command: String): RemoteStream? = error("Stale conversation opened")
        }
        val conn = VoiceConnection(testHost(), "switched", scope, "", "", { emptyList() }, { _, _ -> error("unbound") },
            { ended.countDown() }, transport = fakeTransport(remote), engineFactory = { _, _, _, _, _, _ -> FakeAudioBackend() },
            mainDispatcher = Dispatchers.Unconfined, backend = VoiceBackend.CODEX, ownerTmuxSession = "term1")
        try {
            conn.start(VoiceMode.LIVE, AudioRoute.EARPIECE) { CODEX_THREAD }
            assertTrue(ended.await(3, TimeUnit.SECONDS))
            assertEquals(2, currentReads.get())
            assertTrue((conn.ui.value.phase as VoiceCallPhase.Failed).message.contains("/status"))
        } finally { scope.cancel() }
    }

    @Test fun codexHelloWithoutMediaFailsAndNeverRedials() = runBlocking {
        val stream = PipedRemoteStream()
        val opens = AtomicInteger()
        val ready = CountDownLatch(1)
        val ended = CountDownLatch(1)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val remote = object : LocalVoiceHost() {
            override suspend fun openStream(command: String) = stream.apply {
                opens.incrementAndGet()
                sendLine(helloJson(port = 0))
            }
        }
        val conn = VoiceConnection(testHost(), "ice", scope, "", "", { emptyList() },
            { _, _ -> ready.countDown(); VoiceReadyOutcome.INJECTED }, { ended.countDown() }, transport = fakeTransport(remote),
            engineFactory = { _, _, _, _, _, _ -> FakeAudioBackend() }, mainDispatcher = Dispatchers.Unconfined, backend = VoiceBackend.CODEX)
        conn.start(VoiceMode.LIVE, AudioRoute.EARPIECE) { CODEX_THREAD }
        assertTrue(ready.await(3, TimeUnit.SECONDS))
        assertTrue("SDP hello alone is still connecting", conn.ui.value.isConnecting)
        stream.closeServerStdout()
        assertTrue(ended.await(3, TimeUnit.SECONDS))
        assertTrue(conn.ui.value.phase is VoiceCallPhase.Failed)
        assertEquals(1, opens.get())
        scope.cancel()
    }

    @Test fun lateStartCannotReopenStoppedMic() = runBlocking {
        val stream = PipedRemoteStream()
        val ready = CountDownLatch(1)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val events = CopyOnWriteArrayList<String>()
        val remote = object : LocalVoiceHost() {
            override suspend fun openStream(command: String) = stream.apply { sendLine(helloJson()) }
        }
        val conn = VoiceConnection(testHost(), "late", scope, "", "", { emptyList() },
            { _, _ -> ready.countDown(); VoiceReadyOutcome.INJECTED }, {}, transport = fakeTransport(remote),
            engineFactory = { _, _, _, _, _, _ -> FakeAudioBackend(events = events) }, mainDispatcher = Dispatchers.Unconfined)
        try {
            conn.start(VoiceMode.LIVE, AudioRoute.SPEAKER)
            assertTrue(ready.await(3, TimeUnit.SECONDS))
            stream.sendFrame(VoiceProtocol.MIC_STOP, le(4) { putInt(1) })
            for (id in listOf(1, 2, 2)) stream.sendFrame(VoiceProtocol.MIC_START, le(9) { putInt(id); putInt(16_000); put(1) })
            stream.sendFrame(DesktopProtocol.PING, le(8) { putLong(100) })
            withTimeout(3_000) { while (stream.receivedFrames.none { it.type == DesktopProtocol.PONG }) delay(5) }
            assertFalse("engine.startMic:1" in events)
            assertEquals(1, events.count { it == "engine.startMic:2" })
        } finally {
            conn.hangup()
            stream.close()
            scope.cancel()
        }
    }

    @Test fun staleMatchingHookFieldsAreRefreshedOnceAndResumeUsesPinnedTarget() = runBlocking {
        val old = "11111111-abcd-4321-abcd-123456789012"
        val streams = List(3) { PipedRemoteStream() }
        val now = java.util.concurrent.atomic.AtomicLong(1_000L)
        val commands = CopyOnWriteArrayList<String>()
        val binds = CopyOnWriteArrayList<String>()
        val probes = AtomicInteger()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val remote = object : LocalVoiceHost() {
            override suspend fun run(script: String, timeoutMs: Long, onLine: (String) -> Unit): Int {
                when {
                    "codex current" in script -> { onLine(old); return 1 }
                    "codex bind" in script -> binds += script
                    "@roamtty_session" in script -> onLine("%5|$old|$old|/shared")
                    "#{pane_id}" in script -> onLine("%5")
                }
                return 0
            }
            override suspend fun openStream(command: String): RemoteStream {
                val stream = streams[commands.size]
                stream.sendLine(helloJson(port = 0))
                commands += command
                return stream
            }
        }
        val conn = VoiceConnection(testHost(), "pinned", scope, "", "", { emptyList() },
            { _, _ -> VoiceReadyOutcome.INJECTED }, {}, transport = fakeTransport(remote),
            engineFactory = { _, _, _, _, _, _ -> FakeAudioBackend() }, mainDispatcher = Dispatchers.Unconfined,
            backend = VoiceBackend.CODEX, ownerTmuxSession = "test", clockMs = now::get)
        try {
            conn.start(VoiceMode.LIVE, AudioRoute.EARPIECE) { probes.incrementAndGet(); CODEX_THREAD }
            withTimeout(3000) { while (commands.isEmpty()) delay(10) }
            streams.first().sendFrame(VoiceProtocol.MIC_START, le(9) { putInt(42); putInt(16_000); put(1) })
            withTimeout(3000) { conn.ui.first { it.activeMicStreamId == 42L } }
            streams.first().closeServerStdout()
            withTimeout(5000) { while (commands.size < 2) delay(10) }
            assertEquals(1, probes.get())
            assertTrue(binds.single().contains("codex bind '%5' '$CODEX_THREAD'"))
            assertTrue(commands.all { "--codex-thread $CODEX_THREAD" in it && old !in it && "--codex-cwd '/shared'" in it })
            assertTrue("--resume sess-1" in commands.last())

            // Both resumed attachments complete signaling, then lose ICE before any media starts.
            now.addAndGet(140_000)
            streams[1].closeServerStdout()
            withTimeout(5000) { while (commands.size < 3) delay(10) }
            assertTrue(conn.ui.value.resuming)
            now.addAndGet(151_000)
            streams[2].closeServerStdout()
            withTimeout(3000) { conn.ui.first { it.phase is VoiceCallPhase.Failed } }
            assertEquals(3, commands.size)
            assertEquals(1, probes.get())
        } finally {
            conn.hangup()
            streams.forEach { it.close() }
            scope.cancel()
        }
    }

    @Test fun agyPortMismatchesInEitherDirectionNeverSendF6OrChangeTheEnvironment() = runBlocking {
        for ((startedPort, offeredPort) in listOf(24713 to 32000, 32000 to 24713)) {
            val stream = PipedRemoteStream()
            val ended = CountDownLatch(1)
            val commands = CopyOnWriteArrayList<String>()
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            val remote = object : LocalVoiceHost() {
                override suspend fun run(script: String, timeoutMs: Long, onLine: (String) -> Unit): Int {
                    commands += script
                    if ("@roamtty_agy_mic" in script) onLine("%1|127.0.0.1:$startedPort")
                    return 0
                }
                override suspend fun openStream(command: String) = stream.apply { sendLine(helloJson(port = offeredPort)) }
            }
            val conn = VoiceConnection(testHost(), "wrong-port", scope, "", "", { emptyList() },
                { _, _ -> error("sent F6 to an unconfirmed AGY") }, { ended.countDown() }, transport = fakeTransport(remote),
                engineFactory = { _, _, _, _, _, _ -> FakeAudioBackend() }, mainDispatcher = Dispatchers.Unconfined,
                ownerTmuxSession = "test")
            try {
                conn.start(VoiceMode.LIVE, AudioRoute.EARPIECE)
                assertTrue(stream.shutdownReceived.await(3, TimeUnit.SECONDS))
                stream.closeServerStdout()
                assertTrue(ended.await(3, TimeUnit.SECONDS))
                assertTrue(conn.ui.value.phase is VoiceCallPhase.Failed)
                assertTrue(commands.none { "/voice-mic" in it })
            } finally {
                stream.close()
                scope.cancel()
            }
        }
    }

    @Test fun naturalSpeakerStopWaitsForTheHardwareDrainBeforeEndingTheCall() = runBlocking {
        val stream = PipedRemoteStream()
        val drain = CompletableDeferred<() -> Unit>()
        val ended = CountDownLatch(1)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val audio = FakeAudioBackend(onSpeakerFinish = { drain.complete(it) })
        val remote = object : LocalVoiceHost() {
            override suspend fun openStream(command: String) = stream.apply { sendLine(helloJson()) }
        }
        val conn = VoiceConnection(testHost(), "tail", scope, "", "", { emptyList() },
            { _, _ -> VoiceReadyOutcome.INJECTED }, { ended.countDown() }, transport = fakeTransport(remote),
            engineFactory = { _, _, _, _, _, _ -> audio }, mainDispatcher = Dispatchers.Unconfined,
            remoteEndGraceMs = 15, shutdownGraceMs = 30)
        try {
            conn.start(VoiceMode.LIVE, AudioRoute.EARPIECE)
            withTimeout(3000) { conn.ui.first { it.micPort == 24713 } }
            stream.sendFrame(VoiceProtocol.SPK_START, le(9) { putInt(1); putInt(24_000); put(1) })
            stream.sendFrame(VoiceProtocol.SPK_AUDIO, le(8) { putInt(1); putInt(42) })
            stream.sendFrame(VoiceProtocol.SPK_STOP, le(4) { putInt(1) })
            val finish = withTimeout(3000) { drain.await() }
            stream.closeServerStdout()
            delay(60)
            assertEquals(1L, conn.ui.value.activeSpkStreamId)
            assertTrue(conn.active)
            finish()
            assertTrue(ended.await(2, TimeUnit.SECONDS))
            assertFalse(conn.active)
        } finally {
            stream.close()
            scope.cancel()
        }
    }

    private fun fakeTransport(
        remote: RemoteHost,
        onInstall: suspend () -> String? = { null },
        onMarkInstalled: suspend () -> Unit = {},
    ): VoiceSessionTransport = object : VoiceSessionTransport {
        override val manifestVersion: String = "0.9.9"
        override val udpHostOverride: String = ""
        override val testLoss: Double = 0.0
        override fun targetFor(uname: String): Pair<String, PluginManifest.Target> =
            "linux-x86_64" to PluginManifest.Target("roamtty-desktop.gz", "0".repeat(64), 1024L)
        override suspend fun install(remote: RemoteHost, target: String, build: PluginManifest.Target, onLine: (String) -> Unit): String? =
            onInstall()
        override suspend fun administer(
            host: Host,
            password: String,
            passphrase: String,
            pending: MutableStateFlow<PendingPrompt?>,
            onHandle: (disconnect: () -> Unit) -> Unit,
            block: suspend (RemoteHost) -> Unit,
        ): VoiceSessionTransport.AdministerResult {
            onHandle {}
            block(remote)
            return VoiceSessionTransport.AdministerResult(phase = Phase.CONNECTED)
        }
        override suspend fun markDesktopPluginInstalled(host: Host) { onMarkInstalled() }
    }
}
