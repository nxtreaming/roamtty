package io.itermux.app

import android.Manifest
import android.app.ActivityManager
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.AudioManager
import android.os.Build
import android.os.ParcelFileDescriptor
import android.os.PowerManager
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.rule.ServiceTestRule
import io.itermux.app.data.Host
import io.itermux.app.session.SessionService
import io.itermux.app.voice.VoiceAudioEngine
import io.itermux.app.voice.VoiceReadyOutcome
import io.itermux.desktop.AudioRoute
import io.itermux.desktop.VoiceMode
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

@RunWith(AndroidJUnit4::class)
class VoiceDeviceLifecycleTest {
    @get:Rule val binding = ServiceTestRule()

    @Before fun ensureMicrophonePermission() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        if (context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            instrumentation.uiAutomation.grantRuntimePermission(context.packageName, Manifest.permission.RECORD_AUDIO)
        }
    }

    @Test fun naturalSpeakerStopPlaysQueuedPcmAndClearInterruptsIt() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        ActivityScenario.launch(MainActivity::class.java).use {
            val engine = VoiceAudioEngine(context, { _, _, _, _ -> }, {}, {})
            try {
                engine.beginSession(AudioRoute.SPEAKER)
                for (interrupt in listOf(false, true)) {
                    val id = if (interrupt) 2L else 1L
                    assertNull(engine.startSpeaker(id, 24_000, 1))
                    // Ten 60ms PCM chunks fit the engine queue. Silence keeps this hardware test quiet.
                    val chunk = ByteArray(2 * 24_000 * 60 / 1_000)
                    val started = android.os.SystemClock.elapsedRealtime()
                    repeat(10) { engine.writeSpeaker(id, chunk, 0, chunk.size) }
                    val drained = CountDownLatch(1)
                    engine.finishSpeaker(id) { drained.countDown() }
                    if (interrupt) {
                        Thread.sleep(50)
                        assertTrue(engine.clearSpeaker(id, 1))
                        assertFalse(engine.clearSpeaker(id, 1))
                    }
                    assertTrue("AudioTrack did not finish", drained.await(3, TimeUnit.SECONDS))
                    val elapsed = android.os.SystemClock.elapsedRealtime() - started
                    if (interrupt) assertTrue("CLEAR left queued audio playing for $elapsed ms", elapsed < 500)
                    else assertTrue("STOP discarded queued PCM after $elapsed ms", elapsed >= 530)
                }
            } finally {
                engine.release()
            }
        }
    }

    @Test fun backgroundCaptureAndHangupReleaseMicrophoneAndForegroundType() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val manager = context.getSystemService(AudioManager::class.java)
        val activityManager = context.getSystemService(ActivityManager::class.java)
        val power = context.getSystemService(PowerManager::class.java)
        suspend fun setScreenAwake(awake: Boolean) {
            val automation = InstrumentationRegistry.getInstrumentation().uiAutomation
            val key = if (awake) "KEYCODE_WAKEUP" else "KEYCODE_SLEEP"
            ParcelFileDescriptor.AutoCloseInputStream(automation.executeShellCommand("input keyevent $key")).use { it.readBytes() }
            withTimeout(8_000) { while (power.isInteractive != awake) delay(40) }
            if (awake) {
                ParcelFileDescriptor.AutoCloseInputStream(automation.executeShellCommand("wm dismiss-keyguard")).use { it.readBytes() }
            }
        }
        val before = manager.activeRecordingConfigurations.map { it.clientAudioSessionId }.toSet()
        ActivityScenario.launch(MainActivity::class.java).use { activity ->
            val service = (binding.bindService(Intent(context, SessionService::class.java)) as SessionService.LocalBinder).service
            @Suppress("DEPRECATION")
            fun microphoneForeground(): Boolean {
                // API 30 retains the last type on a bound service even after stopForeground().
                val foreground = activityManager.getRunningServices(Int.MAX_VALUE).any {
                    it.service.className == SessionService::class.java.name && it.foreground
                }
                return foreground && Build.VERSION.SDK_INT >= 30 &&
                    service.foregroundServiceType and ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE != 0
            }
            // Hold the voice SSH handshake on loopback while testing the service and actual audio hardware.
            ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { server ->
                val host = Host(name = "voice-test", address = "127.0.0.1", username = "test", port = server.localPort)
                val chunks = AtomicInteger()
                val rates = listOf(16_000, 24_000, 48_000)
                val recorded = rates.associateWith { CountDownLatch(4) }
                val engine = VoiceAudioEngine(context, { id, _, _, n ->
                    chunks.incrementAndGet()
                    val rate = id.toInt()
                    if (n == rate / 50 * 2) recorded[rate]?.countDown()
                }, {}, {})
                withContext(Dispatchers.Main) {
                    service.startVoice(host, "device-audio", "test", "", VoiceMode.LIVE, AudioRoute.SPEAKER) { _, _ ->
                        VoiceReadyOutcome.SESSION_GONE
                    }
                }
                val socket = withContext(Dispatchers.IO) { server.soTimeout = 8000; server.accept() }
                try {
                    if (Build.VERSION.SDK_INT >= 30) withTimeout(8_000) {
                        while (!microphoneForeground()) delay(40)
                    }
                    engine.beginSession(AudioRoute.SPEAKER)
                    activity.onActivity { assertTrue(it.moveTaskToBack(true)) }
                    withTimeout(8_000) {
                        while (activity.state.isAtLeast(androidx.lifecycle.Lifecycle.State.STARTED)) delay(40)
                    }
                    setScreenAwake(false)
                    for (rate in rates) {
                        assertTrue(engine.startMic(rate.toLong(), rate, 1))
                        assertTrue("Background AudioRecord must deliver 20ms chunks at $rate Hz",
                            recorded.getValue(rate).await(5, TimeUnit.SECONDS))
                    }
                    val newRecordings = manager.activeRecordingConfigurations.filter { it.clientAudioSessionId !in before }
                    assertTrue("Audio HAL reported no new recording session", newRecordings.isNotEmpty())
                    if (Build.VERSION.SDK_INT >= 29) {
                        assertTrue("Android silenced background capture", newRecordings.any { !it.isClientSilenced })
                    }
                    val opened = newRecordings.map { it.clientAudioSessionId }.toSet()
                    assertFalse("Capture unexpectedly woke the screen", power.isInteractive)
                    engine.silenceForHangup()
                    engine.release()
                    withContext(Dispatchers.Main) { service.stopVoice(host.id) }
                    withTimeout(8_000) {
                        while (manager.activeRecordingConfigurations.any { it.clientAudioSessionId in opened } ||
                            microphoneForeground()) delay(40)
                    }
                    setScreenAwake(true)
                    assertFalse("Microphone FGS restarted on wake", microphoneForeground())
                    assertTrue("Audio HAL restarted capture on wake",
                        manager.activeRecordingConfigurations.none { it.clientAudioSessionId in opened })
                    val finalChunks = chunks.get()
                    delay(150)
                    assertEquals("Capture continued after release", finalChunks, chunks.get())
                } finally {
                    if (!power.isInteractive) setScreenAwake(true)
                    socket.close()
                    engine.release()
                    withContext(Dispatchers.Main) { service.stopVoice(host.id) }
                    activity.onActivity { it.finish() }
                }
            }
        }
    }
}
