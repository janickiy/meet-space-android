package com.meetspace.app

import android.Manifest
import android.content.res.Configuration
import android.os.Process
import android.os.SystemClock
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.UiDevice
import com.meetspace.core.media.CallEngine
import com.meetspace.core.media.CallPhase
import com.meetspace.core.media.CallState
import java.io.File
import java.net.URI
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.webrtc.PeerConnection

/** Opt-in, one fresh stage06 room per run. Only the first Pion peer publishes an echo. */
class LiveCallGalleryTest {
    @get:Rule val compose = createEmptyComposeRule()
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val context get() = instrumentation.targetContext
    private val app get() = context.applicationContext as LiveCallApplication
    private val engine get() = app.callEngine

    @Test fun rotateAndSwitchLiveLayouts() = runBlocking {
        assumeTrue(File(context.filesDir, "live-call.properties").isFile)
        val backend = app.liveBackend
        check(URI(backend.input.getProperty("origin")).host in setOf("10.0.2.2", "localhost", "127.0.0.1"))
        val count = backend.input.getProperty("expectedPeers").toInt()
        check(count in setOf(1, 2, 5) && backend.input.getProperty("expectRemoteScreen") != "true")
        val evidence = File(context.cacheDir, "stage06-gallery-$count.json")
        val samples = JSONArray()
        evidence.writeText("[]")
        backend.login()
        val meeting = backend.conference(backend.input.getProperty("conferenceId"))
        val device = UiDevice.getInstance(instrumentation)
        for (permission in listOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO)) {
            instrumentation.uiAutomation.grantRuntimePermission(context.packageName, permission)
        }
        try {
            device.setOrientationNatural()
            compose.waitUntil(15_000) { device.displayRotation == android.view.Surface.ROTATION_0 }
            ActivityScenario.launch(MainActivity::class.java).use {
                try {
                    compose.waitForIdle()
                    engine.prepare(meeting)
                    awaitState("prejoin") { it.phase == CallPhase.PREJOIN }
                    engine.camera(true)
                    engine.microphone(true)
                    awaitState("local tracks") { it.localVideo != null && it.microphone }
                    engine.connect()
                    awaitState("TURN and echo") { state ->
                        state.phase == CallPhase.CONNECTED && state.diagnostics.relay &&
                            state.participants.count { it.online } == count &&
                            state.diagnostics.sentBytes > 0 && (count == 1 ||
                            (state.diagnostics.decodedFrames > 5 && state.diagnostics.receivedAudioBytes > 0))
                    }
                    val initial = sample()
                    val expectedTracks = if (count == 1) 0 else 1
                    assertEquals(expectedTracks, initial.state.videos.size)
                    assertEquals(expectedTracks, initial.state.receivedMicrophoneIds.size)
                    val tags = initial.state.participants.filter { it.online }.mapTo(mutableSetOf()) {
                        if (it.id == initial.state.participantId) "call-participant-self" else "call-participant-${it.id}"
                    }
                    assertTrue(tags.size == count && "call-participant-self" in tags)
                    val natural = context.resources.configuration.orientation
                    fun record(gallery: Boolean, orientation: Int) {
                        val tiles = inspectLayout(tags, gallery, orientation)
                        val current = sample()
                        samples.put(current.metrics(initial, orientation, gallery, tiles))
                        evidence.writeText(samples.toString())
                        assertEquals(CallPhase.CONNECTED, current.state.phase)
                        assertTrue(current.state.camera && current.state.microphone && current.state.diagnostics.relay)
                        assertTrue("PeerConnection replaced", current.peer === initial.peer)
                        assertEquals(initial.generation, current.generation)
                        assertTrue("Camera recreated", current.state.localVideo === initial.state.localVideo)
                        assertTrue("Remote video subscriptions changed", initial.state.videos.toSet() == current.state.videos.toSet())
                        assertTrue("Remote audio subscriptions changed", initial.audio == current.audio)
                    }
                    compose.onNodeWithTag("call-layout-gallery").performClick()
                    record(true, natural)
                    compose.onNodeWithTag("call-layout-speaker").performClick()
                    record(false, natural)
                    device.setOrientationLeft()
                    val rotated = if (natural == Configuration.ORIENTATION_LANDSCAPE)
                        Configuration.ORIENTATION_PORTRAIT else Configuration.ORIENTATION_LANDSCAPE
                    awaitRotation(rotated)
                    record(false, rotated)
                    compose.onNodeWithTag("call-layout-gallery").performClick()
                    record(true, rotated)
                    device.setOrientationNatural()
                    awaitRotation(natural)
                    awaitState("RTP advances after rotation") {
                        it.diagnostics.sentBytes > initial.state.diagnostics.sentBytes &&
                            (count == 1 || it.diagnostics.decodedFrames > initial.decoded)
                    }
                    record(true, natural)
                } finally {
                    engine.leave()
                    awaitState("cleanup") { it.phase == CallPhase.IDLE }
                    assertTrue(engine.state.value.videos.isEmpty() && engine.state.value.localVideo == null)
                }
            }
        } finally {
            device.unfreezeRotation()
        }
    }

    private suspend fun awaitState(step: String, ready: (CallState) -> Boolean) {
        val done = withTimeoutOrNull(60_000) {
            while (!ready(engine.state.value)) {
                check(engine.state.value.phase != CallPhase.FAILED) { "Call failed at $step" }
                delay(100)
            }
            true
        }
        assertTrue("Timed out at $step, phase=${engine.state.value.phase}", done == true)
    }

    private fun awaitRotation(orientation: Int) {
        compose.waitUntil(15_000) {
            val root = compose.onAllNodesWithTag("call-screen").fetchSemanticsNodes(atLeastOneRootRequired = false)
                .singleOrNull()?.boundsInRoot
            context.resources.configuration.orientation == orientation && root != null &&
                root.width > 0 && root.height > 0 && (root.width > root.height) == (orientation == Configuration.ORIENTATION_LANDSCAPE)
        }
    }

    private fun inspectLayout(expected: Set<String>, gallery: Boolean, orientation: Int): JSONArray {
        val mode = if (gallery) "gallery" else "speaker"
        compose.onNodeWithTag("call-layout-$mode").assertIsSelected()
        val featured = compose.onAllNodesWithTag("call-featured-video", useUnmergedTree = true)
        featured.assertCountEquals(if (gallery) 0 else 1)
        val grid = compose.onNodeWithTag("call-grid", useUnmergedTree = true)
        val frame = grid.fetchSemanticsNode().boundsInRoot
        val matcher = SemanticsMatcher("participant tile") {
            val tag = it.config.getOrNull(SemanticsProperties.TestTag).orEmpty()
            tag.startsWith("call-participant-") && !tag.endsWith("-mic") && !tag.endsWith("-badge")
        }
        val seen = mutableSetOf<String>()
        val coordinates = JSONArray()
        fun inspectPage() {
            val tiles = compose.onAllNodes(matcher, useUnmergedTree = true).fetchSemanticsNodes()
                .map { it.config[SemanticsProperties.TestTag] to it.boundsInRoot }
                .filter { (_, bounds) -> bounds.width > 0 && bounds.height > 0 }
            assertTrue("No visible participants", tiles.isNotEmpty())
            assertEquals("Duplicate tile", tiles.size, tiles.distinctBy { it.first }.size)
            val bounds = tiles.map { it.second }
            tiles.forEachIndexed { index, (tag, b) ->
                assertTrue("Unknown participant tile", tag in expected)
                seen.add(tag)
                assertTrue("Tile outside stage", b.left >= frame.left - 1 && b.top >= frame.top - 1 &&
                    b.right <= frame.right + 1 && b.bottom <= frame.bottom + 1)
                assertFalse("Overlapping tiles", bounds.take(index).any { it.overlaps(b) })
                coordinates.put(JSONArray(listOf(b.left, b.top, b.right, b.bottom)))
            }
            if (expected.size == 2) {
                assertEquals(2, bounds.size)
                val (a, b) = bounds
                assertEquals(a.width, b.width, 1f)
                assertEquals(a.height, b.height, 1f)
                if (orientation == Configuration.ORIENTATION_PORTRAIT) assertEquals(a.left, b.left, 1f)
                else assertEquals(a.top, b.top, 1f)
            }
        }
        inspectPage()
        // Short landscape screens intentionally scroll the five-person grid. Speaker
        // mode pages thumbnails and may change the featured speaker between samples.
        if (gallery && expected.size == 5 && seen != expected) {
            grid.performScrollToIndex(2)
            inspectPage()
            grid.performScrollToIndex(0)
        }
        if (!gallery && expected.size == 5 && seen != expected) {
            val pages = compose.onAllNodes(SemanticsMatcher("speaker page") {
                it.config.getOrNull(SemanticsProperties.TestTag)?.startsWith("call-speaker-page-") == true
            }).fetchSemanticsNodes().size
            for (page in 2..pages) {
                compose.onNodeWithTag("call-speaker-page-$page").performClick()
                compose.waitForIdle()
                inspectPage()
            }
            compose.onNodeWithTag("call-speaker-page-1").performClick()
            compose.waitForIdle()
        }
        assertTrue("Missing participant tiles", seen == expected)
        return coordinates
    }

    private class Sample(
        val peer: PeerConnection, val generation: Long, val state: CallState, val audio: Map<*, *>,
        val decoded: Long, val dropped: Long?, val wall: Long = SystemClock.elapsedRealtime(),
        val cpu: Long = Process.getElapsedCpuTime(),
    ) {
        fun metrics(start: Sample, orientation: Int, gallery: Boolean, tiles: JSONArray) = JSONObject()
            .put("orientation", orientation).put("gallery", if (gallery) 1 else 0).put("tileBoundsPx", tiles)
            .put("generation", generation).put("samePeer", if (peer === start.peer) 1 else 0)
            .put("videoSubscriptions", state.videos.size).put("audioSubscriptions", audio.size)
            .put("elapsedMs", wall - start.wall).put("processCpuMs", cpu - start.cpu)
            .put("framesDecoded", decoded).put("framesDropped", dropped ?: JSONObject.NULL)
            .put("sentBytes", state.diagnostics.sentBytes).put("receivedBytes", state.diagnostics.receivedBytes)
    }

    // Read the private native peer on its owning actor. Never serialize the session,
    // participant/track identifiers, SDP, or raw stats. A missing counter isn't zero.
    private fun sample(): Sample {
        val result = CompletableFuture<Sample>()
        val action: suspend () -> Unit = {
            try {
                fun field(name: String) = CallEngine::class.java.getDeclaredField(name)
                    .apply { isAccessible = true }.get(engine)
                val peer = field("pc") as PeerConnection
                val generation = field("generation") as Long
                val audio = (field("receivedAudio") as Map<*, *>).toMap()
                val state = engine.state.value
                peer.getStats { report ->
                    val inbound = report.statsMap.values.filter { it.type == "inbound-rtp" && it.members["kind"] == "video" }
                    fun sum(key: String) = inbound.mapNotNull { (it.members[key] as? Number)?.toLong() }
                        .takeIf { it.isNotEmpty() && it.size == inbound.size }?.sum()
                    result.complete(Sample(peer, generation, state, audio, sum("framesDecoded") ?: state.diagnostics.decodedFrames,
                        sum("framesDropped")))
                }
            } catch (failure: Throwable) {
                result.completeExceptionally(failure)
            }
        }
        CallEngine::class.java.declaredMethods.single { it.name == "enqueue" }
            .apply { isAccessible = true }.invoke(engine, action)
        return result.get(10, TimeUnit.SECONDS)
    }
}
