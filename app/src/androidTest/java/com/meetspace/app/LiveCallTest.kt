package com.meetspace.app

import android.Manifest
import android.content.res.Configuration
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.By
import androidx.test.uiautomator.Until
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import org.junit.Rule
import org.json.JSONArray
import org.json.JSONObject
import android.os.Build
import com.meetspace.core.media.CallPhase
import java.io.File
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.Before
import org.junit.After

/** Real Android libwebrtc ↔ HTTPS/WSS backend ↔ Pion SFU ↔ four Pion peers, forced TURN. */
class LiveCallTest {
    @get:Rule val compose = createEmptyComposeRule()

    private fun rotateAndReturn(device: UiDevice, active: () -> Boolean) {
        val natural = context.resources.configuration.orientation
        val rotated = if (natural == Configuration.ORIENTATION_LANDSCAPE)
            Configuration.ORIENTATION_PORTRAIT else Configuration.ORIENTATION_LANDSCAPE
        device.setOrientationLeft()
        waitFor("rotated call") { context.resources.configuration.orientation == rotated && active() }
        device.setOrientationNatural()
        waitFor("natural orientation") { context.resources.configuration.orientation == natural && active() }
    }

    @Before fun dismissSystemSurfaces() { UiDevice.getInstance(InstrumentationRegistry.getInstrumentation()).apply { pressBack(); pressHome(); setOrientationNatural() } }
    @After fun closeSystemSurfaces() { UiDevice.getInstance(InstrumentationRegistry.getInstrumentation()).apply { pressBack(); pressHome(); setOrientationNatural(); unfreezeRotation() } }
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val app get() = context.applicationContext as LiveCallApplication
    private fun waitFor(label: String, timeout: Long = 45_000, condition: () -> Boolean) {
        val until = System.currentTimeMillis() + timeout
        while (System.currentTimeMillis() < until) {
            val state = app.callEngine.state.value
            File(context.cacheDir, "stage06-progress.txt").writeText("step=$label; phase=${state.phase}; stats=${state.diagnostics}; events=${app.liveBackend.eventCounts}")
            if (condition()) return
            if (app.callEngine.state.value.phase == CallPhase.FAILED) fail("$label: ${app.callEngine.state.value.error}")
            Thread.sleep(100)
        }
        fail("Timed out: $label; phase=${app.callEngine.state.value.phase}; error=${app.callEngine.state.value.error}")
    }
    @Test fun nativeCameraRelayReconnectAndCleanup() = runBlocking {
        assumeTrue(File(context.filesDir, "live-call.properties").isFile)
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        instrumentation.uiAutomation.grantRuntimePermission(context.packageName, Manifest.permission.CAMERA)
        instrumentation.uiAutomation.grantRuntimePermission(context.packageName, Manifest.permission.RECORD_AUDIO)
        val engine = app.callEngine
        val backend = app.liveBackend
        backend.login()
        val meeting = backend.conference(backend.input.getProperty("conferenceId"))
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            Thread.sleep(1500)
            engine.prepare(meeting)
            waitFor("prejoin") { engine.state.value.phase == CallPhase.PREJOIN }
            engine.camera(true); engine.microphone(true)
            waitFor("preview") { engine.state.value.localVideo != null && engine.state.value.microphone }
            engine.connect()
            waitFor("connected", 60_000) { engine.state.value.phase == CallPhase.CONNECTED }
            waitFor("relay + decoded echo", 60_000) { engine.state.value.diagnostics.relay && engine.state.value.diagnostics.decodedFrames > 5 && engine.state.value.diagnostics.receivedAudioBytes > 0 && engine.state.value.diagnostics.sentBytes > 0 }
            File(context.cacheDir, "stage06-native-evidence.txt").writeText("initial=${engine.state.value.diagnostics}\n")
            assertEquals(backend.input.getProperty("expectedPeers", "5").toInt(), engine.state.value.participants.count { it.online })
            if (backend.input.getProperty("expectRemoteScreen") == "true") assertTrue(engine.state.value.videos.any { it.screen })
            val device = UiDevice.getInstance(instrumentation)
            device.takeScreenshot(File(context.cacheDir, "stage06-live-call.png"))
            val preview = engine.state.value.localVideo
            val offers = backend.eventCounts["media.answer"]?.get()
            engine.camera(true)
            engine.microphone(true)
            engine.switchCamera()
            val encoded = engine.state.value.diagnostics.sentBytes
            val decoded = engine.state.value.diagnostics.decodedFrames
            waitFor("echo after camera switch") {
                engine.state.value.diagnostics.sentBytes > encoded && engine.state.value.diagnostics.decodedFrames > decoded
            }
            assertSame(preview, engine.state.value.localVideo)
            assertEquals(offers, backend.eventCounts["media.answer"]?.get())
            rotateAndReturn(device) { engine.state.value.phase == CallPhase.CONNECTED }
            scenario.recreate()
            waitFor("rotation retains media") { engine.state.value.phase == CallPhase.CONNECTED && engine.state.value.localVideo != null }
            engine.camera(false); engine.microphone(false)
            waitFor("capture off") { !engine.state.value.camera && !engine.state.value.microphone && engine.state.value.localVideo == null }
            backend.lastSocket!!.cancel()
            waitFor("reconnecting observed") { engine.state.value.phase == CallPhase.RECONNECTING }
            waitFor("reconnected", 60_000) { engine.state.value.phase == CallPhase.CONNECTED && engine.state.value.participants.size == backend.input.getProperty("expectedPeers", "5").toInt() && engine.state.value.diagnostics.relay }
            engine.camera(true)
            waitFor("decode after reconnect", 60_000) { engine.state.value.diagnostics.decodedFrames > 5 }
            File(context.cacheDir, "stage06-native-evidence.txt").appendText("reconnected=${engine.state.value.diagnostics}\n")
            engine.leave()
            waitFor("left") { engine.state.value.phase == CallPhase.IDLE }
            assertNull(engine.state.value.localVideo)
            assertTrue(engine.state.value.videos.isEmpty())
            assertTrue(engine.state.value.routes.isEmpty())
            engine.prepare(meeting); waitFor("prepare again") { engine.state.value.phase == CallPhase.PREJOIN }
            engine.connect(); waitFor("rejoin", 60_000) { engine.state.value.phase == CallPhase.CONNECTED }
            engine.leave(); waitFor("second cleanup") { engine.state.value.phase == CallPhase.IDLE }
        }
    }
    @Test fun screenConsentBackgroundAndStop() = runBlocking {
        assumeTrue(File(context.filesDir, "live-call.properties").isFile)
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        if (Build.VERSION.SDK_INT >= 33) instrumentation.uiAutomation.grantRuntimePermission(context.packageName, Manifest.permission.POST_NOTIFICATIONS)
        val engine = app.callEngine; val backend = app.liveBackend
        backend.login(); val meeting = backend.conference(backend.input.getProperty("conferenceId"))
        val device = UiDevice.getInstance(instrumentation)
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            Thread.sleep(1500)
            engine.prepare(meeting); waitFor("screen prejoin") { engine.state.value.phase == CallPhase.PREJOIN }
            engine.connect(); waitFor("screen connected") { engine.state.value.phase == CallPhase.CONNECTED }
            val samples = JSONArray()
            fun startSharing() {
                compose.onNodeWithTag("call-meeting-options").performClick()
                compose.onNodeWithTag("call-screen-share-action").performScrollTo().performClick()
                approveFullScreenConsent(device) { engine.state.value.sharing }
                waitFor("projection active") { engine.state.value.sharing && engine.state.value.localScreen != null }
            }
            fun sample(label: String) {
                // Capture on a moving surface even when no remote video is being published.
                val pulse = object : android.view.View(context) {
                    override fun onDraw(canvas: android.graphics.Canvas) {
                        canvas.drawColor(if (android.os.SystemClock.uptimeMillis() % 100 < 50)
                            android.graphics.Color.BLUE else android.graphics.Color.WHITE)
                        postInvalidateOnAnimation()
                    }
                }
                scenario.onActivity { it.addContentView(pulse, android.view.ViewGroup.LayoutParams(100, 100)) }
                try {
                    val first = engine.state.value.diagnostics.screenFramesEncoded
                    waitFor("screen RTP $label", 30_000) {
                        val stats = engine.state.value.diagnostics
                        stats.screenFramesEncoded > first && stats.screenEncodedFps != null
                    }
                    val before = engine.state.value.diagnostics.screenFramesEncoded
                    waitFor("next same-stream sample $label", 20_000) {
                        val stats = engine.state.value.diagnostics
                        stats.screenFramesEncoded > before && stats.screenEncodedFps != null
                    }
                    val end = engine.state.value.diagnostics
                    val fps = checkNotNull(end.screenEncodedFps)
                    samples.put(JSONObject().put("step", label).put("from", before).put("to", end.screenFramesEncoded).put("fps", fps))
                    File(context.cacheDir, "stage06-screen-fps.json").writeText(samples.toString())
                    assertTrue("Screen FPS $label = $fps", fps > 0 && fps <= 16.0)
                } finally {
                    instrumentation.runOnMainSync { (pulse.parent as? android.view.ViewGroup)?.removeView(pulse) }
                }
            }
            startSharing()
            sample("initial")
            scenario.recreate()
            waitFor("screen survives recreation") { engine.state.value.sharing && engine.state.value.phase == CallPhase.CONNECTED }
            rotateAndReturn(device) { engine.state.value.sharing }
            sample("afterRotation")
            backend.lastSocket!!.cancel()
            waitFor("projection stopped during reconnect") {
                engine.state.value.phase == CallPhase.RECONNECTING && !engine.state.value.sharing && engine.state.value.localScreen == null
            }
            waitFor("reconnected without projection") { engine.state.value.phase == CallPhase.CONNECTED && !engine.state.value.sharing }
            startSharing()
            sample("freshConsentAfterReconnect")
            device.pressHome(); Thread.sleep(1500)
            assertTrue(engine.state.value.sharing)
            assertFalse(engine.state.value.microphone); assertFalse(engine.state.value.camera)
            device.openNotification()
            // Android may collapse a low-priority service below other notifications.
            val row = By.res("com.android.systemui", "expandableNotificationRow")
                .hasDescendant(By.text("MeetSpace • экран виден участникам"))
            val notification = device.wait(Until.findObject(row), 10_000)
            assertNotNull("Screen sharing notification", notification)
            fun stopAction() = device.findObject(row)?.let { item ->
                item.findObject(By.text("Остановить")) ?: item.findObject(By.desc("Остановить"))
            }
            if (stopAction() == null) {
                notification!!.findObject(By.res("android", "expand_button"))?.click()
            }
            var stop = stopAction()
            val deadline = android.os.SystemClock.elapsedRealtime() + 5_000
            while (stop == null && android.os.SystemClock.elapsedRealtime() < deadline) {
                Thread.sleep(100)
                stop = stopAction()
            }
            assertNotNull("Foreground notification stop action", stop)
            stop!!.click()
            waitFor("notification stops projection") { !engine.state.value.sharing && engine.state.value.localScreen == null }
            engine.leave(); waitFor("screen cleanup") { engine.state.value.phase == CallPhase.IDLE }
        }
    }

    @Test fun deniedCameraAllowsListening() = runBlocking {
        assumeTrue(File(context.filesDir, "live-call.properties").isFile)
        val engine = app.callEngine; val backend = app.liveBackend
        backend.login(); val meeting = backend.conference(backend.input.getProperty("conferenceId"))
        val device = UiDevice.getInstance(InstrumentationRegistry.getInstrumentation())
        ActivityScenario.launch(MainActivity::class.java).use {
            Thread.sleep(1500)
            engine.prepare(meeting); waitFor("permission prejoin") { engine.state.value.phase == CallPhase.PREJOIN }
            compose.onNodeWithTag("call-camera").performClick()
            val deny = device.wait(Until.findObject(By.res("com.android.permissioncontroller:id/permission_deny_button")), 5000)
            assertNotNull("Revoke camera permission before this opt-in test", deny)
            deny!!.click()
            waitFor("denial visible") { engine.state.value.error != null }
            assertFalse(engine.state.value.camera); assertNull(engine.state.value.localVideo)
            engine.connect(); waitFor("listening without camera") { engine.state.value.phase == CallPhase.CONNECTED }
            engine.leave(); waitFor("denial cleanup") { engine.state.value.phase == CallPhase.IDLE }
        }
    }

    @Test fun lostNetworkReconnectsWithDevicesOff() = runBlocking {
        assumeTrue(File(context.filesDir, "live-call.properties").isFile)
        val engine = app.callEngine; val backend = app.liveBackend
        backend.login(); val meeting = backend.conference(backend.input.getProperty("conferenceId"))
        val device = UiDevice.getInstance(InstrumentationRegistry.getInstrumentation())
        ActivityScenario.launch(MainActivity::class.java).use {
            Thread.sleep(1500); engine.prepare(meeting)
            waitFor("network prejoin") { engine.state.value.phase == CallPhase.PREJOIN }
            val automation = InstrumentationRegistry.getInstrumentation().uiAutomation
            automation.grantRuntimePermission(context.packageName, Manifest.permission.CAMERA)
            automation.grantRuntimePermission(context.packageName, Manifest.permission.RECORD_AUDIO)
            engine.camera(true)
            engine.microphone(true)
            waitFor("devices before network loss") { engine.state.value.localVideo != null && engine.state.value.microphone }
            engine.connect()
            waitFor("before network loss") {
                engine.state.value.phase == CallPhase.CONNECTED && engine.state.value.diagnostics.sentBytes > 0
            }
            try {
                device.executeShellCommand("svc data disable"); device.executeShellCommand("svc wifi disable")
                waitFor("network loss observed", 40_000) { engine.state.value.phase == CallPhase.RECONNECTING }
            } finally { device.executeShellCommand("svc wifi enable"); device.executeShellCommand("svc data enable") }
            waitFor("network restored", 60_000) { engine.state.value.phase == CallPhase.CONNECTED && engine.state.value.diagnostics.relay }
            assertFalse(engine.state.value.microphone); assertFalse(engine.state.value.camera)
            assertNull(engine.state.value.localVideo)
            engine.leave(); waitFor("network cleanup") { engine.state.value.phase == CallPhase.IDLE }
        }
    }
    @Test fun unreachableTurnFailsAndRetryRecovers() = runBlocking {
        assumeTrue(File(context.filesDir, "live-call.properties").isFile)
        val engine = app.callEngine; val backend = app.liveBackend
        backend.login(); val meeting = backend.conference(backend.input.getProperty("conferenceId"))
        backend.forceIceFailure = true
        try {
            ActivityScenario.launch(MainActivity::class.java).use {
                Thread.sleep(1500); engine.prepare(meeting)
                waitFor("failed ICE prejoin") { engine.state.value.phase == CallPhase.PREJOIN }
                engine.connect()
                val deadline = System.currentTimeMillis() + 120_000
                while (engine.state.value.phase != CallPhase.FAILED && System.currentTimeMillis() < deadline) Thread.sleep(100)
                assertEquals(CallPhase.FAILED, engine.state.value.phase)
                assertNull(engine.state.value.localVideo); assertTrue(engine.state.value.videos.isEmpty()); assertTrue(engine.state.value.routes.isEmpty())
                val failedAttempt = engine.state.value
                backend.forceIceFailure = false
                engine.retry()
                // retry() queues work on the media actor; the old FAILED snapshot is
                // expected until that command runs. A new FAILED snapshot still fails.
                val retryState = withTimeout(10_000) { engine.state.first { it !== failedAttempt } }
                assertTrue("Retry was not accepted: phase=${retryState.phase}; error=${retryState.error}",
                    retryState.phase in setOf(CallPhase.CONNECTING, CallPhase.RECONNECTING, CallPhase.CONNECTED))
                waitFor("retry after ICE failure", 60_000) { engine.state.value.phase == CallPhase.CONNECTED && engine.state.value.diagnostics.relay }
                engine.leave(); waitFor("ICE cleanup") { engine.state.value.phase == CallPhase.IDLE }
            }
        } finally {
            backend.forceIceFailure = false
        }
    }

}
