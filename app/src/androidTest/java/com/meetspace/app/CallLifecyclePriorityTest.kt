package com.meetspace.app

import android.content.Context
import android.os.SystemClock
import androidx.test.platform.app.InstrumentationRegistry
import com.meetspace.core.data.CallRepository
import com.meetspace.core.data.CallSignaling
import com.meetspace.core.data.MeetingsRepository
import com.meetspace.core.media.CallEngine
import com.meetspace.core.media.CallPhase
import com.meetspace.core.media.CallState
import com.meetspace.core.model.Meeting
import java.lang.reflect.Proxy
import java.time.Instant
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExecutorCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test
import org.webrtc.CameraVideoCapturer
import org.webrtc.CapturerObserver
import org.webrtc.SurfaceTextureHelper
import org.webrtc.VideoCapturer

/** Cancellable control-plane gates; no backend, device capture or user projection consent. */
class CallLifecyclePriorityTest {
    @Test fun reconnectRejectsQueuedProjectionAndReleasesItsForegroundOwner(): Unit = runBlocking {
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val stopped = AtomicInteger()
        val engine = CallEngine(InstrumentationRegistry.getInstrumentation().targetContext,
            unavailable(CallRepository::class.java), unavailable(MeetingsRepository::class.java)) { stopped.incrementAndGet() }
        try {
            actor(engine) {
                state(engine).value = CallState(phase = CallPhase.CONNECTED, conferenceId = meeting.id)
                setField(engine, "wanted", true)
            }
            enqueue(engine) { started.complete(Unit); release.await() }
            withTimeout(5_000) { started.await() }
            engine.reconnectMeeting()
            // The foreground service has started before the actor sees the reconnect.
            engine.startScreen(android.content.Intent(), meeting.id)
            release.complete(Unit)
            actor(engine) {
                assertEquals(CallPhase.RECONNECTING, engine.state.value.phase)
                assertEquals("Rejected start must release foreground ownership", 1, stopped.get())
                assertNull(field<Any?>(engine, "screenCapture"))
            }
        } finally { release.complete(Unit); finish(engine) }
    }

    @Test fun failedCameraDisposalDoesNotRetryOrSkipOtherOwnersOnLeave() {
        val disposals = AtomicInteger()
        val projections = AtomicInteger()
        val engine = CallEngine(InstrumentationRegistry.getInstrumentation().targetContext,
            unavailable(CallRepository::class.java), unavailable(MeetingsRepository::class.java)) { projections.incrementAndGet() }
        val camera = object : VideoCapturer by OwnedCapture() {
            override fun dispose() {
                if (disposals.incrementAndGet() == 1) throw IllegalStateException("Camera already released")
            }
        }
        try {
            actor(engine) {
                state(engine).value = CallState(phase = CallPhase.CONNECTED, conferenceId = meeting.id, camera = true, sharing = true)
                setField(engine, "cameraCapture", camera)
                setField(engine, "screenSessionActive", true)
            }
            engine.leave(updateMembership = false)
            actor(engine) {
                assertEquals("A native handle cannot be disposed twice", 1, disposals.get())
                assertEquals(1, projections.get())
                assertNull(field<Any?>(engine, "cameraCapture"))
                assertEquals(CallPhase.IDLE, engine.state.value.phase)
            }
            engine.prepare(meeting)
            actor(engine) { assertEquals(CallPhase.PREJOIN, engine.state.value.phase) }
        } finally { finish(engine) }
    }

    @Test fun manualReconnectReopensSameMeetingOnceAndStopsDevices(): Unit = runBlocking {
        val first = IdleSignaling()
        val replacement = IdleSignaling()
        val opened = Channel<String>(Channel.UNLIMITED)
        val repository = object : CallRepository {
            override suspend fun openCall(conferenceId: String): CallSignaling {
                opened.send(conferenceId)
                return replacement
            }
        }
        val capture = OwnedCapture()
        val projectionStopped = AtomicBoolean()
        val engine = CallEngine(InstrumentationRegistry.getInstrumentation().targetContext,
            repository, unavailable(MeetingsRepository::class.java)) { projectionStopped.set(true) }
        try {
            actor(engine) {
                state(engine).value = CallState(phase = CallPhase.CONNECTED, conferenceId = meeting.id,
                    title = meeting.title, microphone = true, camera = true, sharing = true, discussionRevision = 5)
                setField(engine, "wanted", true)
                setField(engine, "signaling", first)
                setField(engine, "cameraCapture", capture)
                setField(engine, "screenSessionActive", true)
            }
            engine.reconnectMeeting()
            engine.reconnectMeeting()
            assertEquals(meeting.id, withTimeout(10_000) { opened.receive() })
            actor(engine) {
                val call = engine.state.value
                assertEquals(CallPhase.RECONNECTING, call.phase)
                assertEquals(meeting.title, call.title)
                assertEquals(5L, call.discussionRevision)
                assertFalse(call.microphone)
                assertFalse(call.camera)
                assertFalse(call.sharing)
                assertTrue(first.closed.get())
                assertTrue(capture.stopped.get())
                assertTrue(projectionStopped.get())
                assertFalse(replacement.closed.get())
                assertTrue(opened.tryReceive().isFailure)
            }
        } finally { finish(engine); opened.close() }
        assertTrue(replacement.closed.get())
    }

    @Test fun oldProjectionCallbackCannotInterruptANewerSessionInTheSameCall(): Unit = runBlocking {
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val cancelled = AtomicBoolean()
        val stopped = java.util.concurrent.atomic.AtomicInteger()
        val engine = CallEngine(InstrumentationRegistry.getInstrumentation().targetContext,
            unavailable(CallRepository::class.java), unavailable(MeetingsRepository::class.java)) { stopped.incrementAndGet() }
        try {
            actor(engine) {
                state(engine).value = CallState(phase = CallPhase.CONNECTED, conferenceId = meeting.id, sharing = true)
                setField(engine, "screenSessionActive", true)
                setField(engine, "screenSession", 2L)
            }
            enqueue(engine) {
                started.complete(Unit)
                try { release.await() } finally { if (!release.isCompleted) cancelled.set(true) }
            }
            withTimeout(5_000) { started.await() }
            CallEngine::class.java.getDeclaredMethod("requestScreenStop", java.lang.Long.TYPE, String::class.java, String::class.java)
                .apply { isAccessible = true }.invoke(engine, 1L, meeting.id, null)
            SystemClock.sleep(100)
            assertFalse("An old projection callback must not cancel the next session's operation", cancelled.get())
            release.complete(Unit)
            actor(engine) { assertTrue(engine.state.value.sharing); assertEquals(CallPhase.CONNECTED, engine.state.value.phase); assertEquals(0, stopped.get()) }
            engine.stopScreen(meeting.id)
            actor(engine) { assertFalse(engine.state.value.sharing); assertEquals(1, stopped.get()) }
        } finally { release.complete(Unit); finish(engine) }
    }

    @Test fun stoppingQueuedScreenStartDoesNotConsumeItsOldConsent(): Unit = runBlocking {
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val stopped = java.util.concurrent.atomic.AtomicInteger()
        val engine = CallEngine(InstrumentationRegistry.getInstrumentation().targetContext,
            unavailable(CallRepository::class.java), unavailable(MeetingsRepository::class.java)) { stopped.incrementAndGet() }
        try {
            actor(engine) { state(engine).value = CallState(phase = CallPhase.CONNECTED, conferenceId = meeting.id) }
            enqueue(engine) { started.complete(Unit); release.await() }
            withTimeout(5_000) { started.await() }
            engine.startScreen(android.content.Intent(), meeting.id)
            engine.stopScreen(meeting.id)
            release.complete(Unit)
            actor(engine) {
                assertEquals("Stopped queued consent must not enter native startup", 0, stopped.get())
                assertFalse(engine.state.value.sharing)
                assertNull(field<Any?>(engine, "screenSource"))
                assertNull(field<Any?>(engine, "screenCapture"))
            }
        } finally { release.complete(Unit); finish(engine) }
    }

    @Test fun screenStopPreemptsSlowPresenceAndReleasesProjectionOwner(): Unit = runBlocking {
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val stopped = java.util.concurrent.atomic.AtomicInteger()
        val engine = CallEngine(InstrumentationRegistry.getInstrumentation().targetContext,
            unavailable(CallRepository::class.java), unavailable(MeetingsRepository::class.java)) { stopped.incrementAndGet() }
        try {
            actor(engine) {
                state(engine).value = CallState(phase = CallPhase.CONNECTED, conferenceId = meeting.id, sharing = true)
                setField(engine, "screenSessionActive", true)
            }
            enqueue(engine) { started.complete(Unit); release.await() }
            withTimeout(5_000) { started.await() }
            engine.stopScreen(meeting.id)
            assertTrue("Stop must release the projection owner before a control-plane request finishes",
                waitUntil(3_000) { stopped.get() == 1 && !engine.state.value.sharing })
            assertFalse(release.isCompleted)
            engine.stopScreen(meeting.id)
            actor(engine) { assertEquals("Repeated stop cannot release another owner", 1, stopped.get()) }
        } finally { release.complete(Unit); finish(engine) }
    }

    @Test fun leavingCurrentDirectCallPreservesANewerQueuedPreview(): Unit = runBlocking {
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val engine = newEngine(unavailable(MeetingsRepository::class.java))
        val previous = "66666666-6666-4666-8666-666666666666"
        val next = "88888888-8888-4888-8888-888888888888"
        try {
            actor(engine) { state(engine).value = CallState(phase = CallPhase.PREJOIN, directCallId = previous) }
            enqueue(engine) { started.complete(Unit); release.await() }
            withTimeout(5_000) { started.await() }
            engine.prepareDirectPreview(next, "Next")
            engine.leaveDirect(previous)
            assertTrue("Scoped leave must preserve a newer queued direct-call request", waitUntil(3_000) { engine.state.value.directCallId == next })
            assertFalse(release.isCompleted)
            engine.leaveDirect(previous)
            actor(engine) { assertEquals(next, engine.state.value.directCallId) }
        } finally { release.complete(Unit); finish(engine) }
    }

    @Test fun leavingQueuedDirectPreviewCannotOpenItOrCancelTheNextCall(): Unit = runBlocking {
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val engine = newEngine(unavailable(MeetingsRepository::class.java))
        val previous = "66666666-6666-4666-8666-666666666666"
        val next = "88888888-8888-4888-8888-888888888888"
        try {
            enqueue(engine) { started.complete(Unit); release.await() }
            withTimeout(5_000) { started.await() }
            engine.prepareDirectPreview(previous, "Previous")
            engine.leaveDirect(previous)
            engine.prepareDirectPreview(next, "Next")
            release.complete(Unit)
            actor(engine) { assertEquals(next, engine.state.value.directCallId); assertEquals(CallPhase.PREJOIN, engine.state.value.phase) }
            engine.leaveDirect(previous)
            actor(engine) { assertEquals("Late cleanup of an old ID cannot cancel the newer call", next, engine.state.value.directCallId) }
            engine.leaveDirect(next)
            actor(engine) { assertEquals(CallPhase.IDLE, engine.state.value.phase) }
        } finally { release.complete(Unit); finish(engine) }
    }

    @Test fun idleEstablishedScreenShareSurvivesDeviceOnlyPause() {
        val stoppedProjection = java.util.concurrent.atomic.AtomicInteger()
        val engine = CallEngine(InstrumentationRegistry.getInstrumentation().targetContext,
            unavailable(CallRepository::class.java), unavailable(MeetingsRepository::class.java)) { stoppedProjection.incrementAndGet() }
        val capture = OwnedCapture()
        try {
            actor(engine) {
                state(engine).value = CallState(phase = CallPhase.CONNECTED, conferenceId = meeting.id, camera = true, microphone = true, sharing = true)
                setField(engine, "cameraCapture", capture)
                setField(engine, "screenSessionActive", true)
            }
            engine.pauseDevices()
            actor(engine) {
                assertTrue(capture.stopped.get())
                assertFalse(engine.state.value.camera); assertFalse(engine.state.value.microphone)
                assertTrue(engine.state.value.sharing)
                assertEquals(CallPhase.CONNECTED, engine.state.value.phase)
                assertEquals(0, stoppedProjection.get())
            }
        } finally { finish(engine) }
    }

    @Test fun pauseDuringSlowConferenceLookupReleasesCameraBeforeTheRequestCompletes(): Unit = runBlocking {
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Meeting>()
        val meetings = object : MeetingsRepository by unavailable(MeetingsRepository::class.java) {
            override suspend fun conference(id: String): Meeting { started.complete(Unit); return release.await() }
        }
        val engine = newEngine(meetings)
        val capture = OwnedCapture()
        try {
            actor(engine) {
                state(engine).value = CallState(phase = CallPhase.PREJOIN, conferenceId = meeting.id, title = meeting.title, camera = true)
                setField(engine, "cameraCapture", capture)
            }
            engine.connect()
            withTimeout(5_000) { started.await() }
            engine.microphone(true); engine.camera(true)
            engine.pauseDevices()
            assertTrue("Background pause must release the owned camera before a slow request finishes",
                waitUntil(3_000) { capture.stopped.get() && !engine.state.value.camera })
            assertFalse("Cleanup must not wait for a successful network response", release.isCompleted)
            assertTrue("Interrupted setup remains an explicit retry state", engine.state.value.phase in setOf(CallPhase.FAILED, CallPhase.PREJOIN))
            assertNull(engine.state.value.localVideo)
            actor(engine) { assertNull("Old queued enables cannot recreate the factory", field<Any?>(engine, "factory")) }
            engine.leave(updateMembership = false)
            actor(engine) { assertEquals(CallPhase.IDLE, engine.state.value.phase) }
            engine.prepare(meeting)
            actor(engine) { assertEquals("Lifecycle cancellation must retain the actor", CallPhase.PREJOIN, engine.state.value.phase) }
        } finally {
            release.completeExceptionally(IllegalStateException("Offline gate cleanup"))
            finish(engine)
        }
    }

    @Test fun leavePreemptsSlowPresenceAndRepeatedLifecycleRequestsKeepActorUsable(): Unit = runBlocking {
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val signaling = object : CallSignaling {
            override val iceConfiguration = "unused"
            override val messages = Channel<String>(1)
            val closed = AtomicBoolean()
            override fun send(envelope: String) = true
            override suspend fun presence(connectionId: String, sequence: Long, microphone: Boolean, camera: Boolean, screen: Boolean) {
                started.complete(Unit); release.await()
            }
            override fun close() { closed.set(true); messages.close() }
        }
        val engine = newEngine(unavailable(MeetingsRepository::class.java))
        val capture = OwnedCapture()
        try {
            actor(engine) {
                state(engine).value = CallState(phase = CallPhase.CONNECTED, conferenceId = meeting.id, title = meeting.title, microphone = true, camera = true)
                setField(engine, "cameraCapture", capture)
                setField(engine, "signaling", signaling)
            }
            enqueue(engine) { signaling.presence("offline", 1, true, true, false) }
            withTimeout(5_000) { started.await() }
            // These enables belong to the old call and may not restore devices after leave.
            engine.microphone(true); engine.camera(true)
            engine.leave(updateMembership = false)
            assertTrue("Leave must close signaling and capture without waiting for presence",
                waitUntil(3_000) { signaling.closed.get() && capture.stopped.get() && engine.state.value.phase == CallPhase.IDLE })
            assertFalse(release.isCompleted)
            actor(engine) {
                assertFalse(engine.state.value.microphone); assertFalse(engine.state.value.camera)
                assertNull(field<Any?>(engine, "factory"))
            }
            repeat(3) { engine.pauseDevices(); engine.leave(updateMembership = false) }
            actor(engine) { assertEquals(CallPhase.IDLE, engine.state.value.phase) }
            engine.prepare(meeting)
            actor(engine) { assertEquals(CallPhase.PREJOIN, engine.state.value.phase) }
        } finally {
            release.complete(Unit)
            finish(engine)
        }
    }

    @Test fun replacedDeadlineCannotFailNextNegotiationInSameConnection() {
        val engine = newEngine(unavailable(MeetingsRepository::class.java))
        val deadline = CallEngine::class.java.getDeclaredMethod("deadline", java.lang.Long.TYPE, String::class.java)
            .apply { isAccessible = true }
        try {
            engine.prepare(meeting)
            val replaced = CompletableDeferred<Unit>()
            enqueue(engine) {
                deadline.invoke(engine, 0L, "Expired offer")
                // The old timeout is already queued behind this command. Cancelling its Job alone is too late.
                field<kotlinx.coroutines.Job>(engine, "timer").join()
                deadline.invoke(engine, 60_000L, "Next offer")
                replaced.complete(Unit)
            }
            runBlocking { withTimeout(5_000) { replaced.await() } }
            actor(engine) { assertEquals(CallPhase.PREJOIN, engine.state.value.phase) }
        } finally { finish(engine) }
    }

    @Test fun switchErrorFromReleasedCameraCannotReachReplacement() {
        val engine = newEngine(unavailable(MeetingsRepository::class.java))
        val handler = CompletableDeferred<CameraVideoCapturer.CameraSwitchHandler>()
        val capture = object : CameraVideoCapturer, VideoCapturer by OwnedCapture() {
            override fun switchCamera(callback: CameraVideoCapturer.CameraSwitchHandler) { handler.complete(callback) }
            override fun switchCamera(callback: CameraVideoCapturer.CameraSwitchHandler, name: String) = switchCamera(callback)
        }
        try {
            engine.prepare(meeting)
            actor(engine) {
                setField(engine, "cameraCapture", capture)
                state(engine).value = engine.state.value.copy(camera = true)
            }
            engine.switchCamera()
            val callback = runBlocking { withTimeout(5_000) { handler.await() } }
            engine.camera(false)
            actor(engine) { setField(engine, "cameraCapture", OwnedCapture()) }
            callback.onCameraSwitchError("late")
            actor(engine) { assertNull(engine.state.value.error) }
        } finally { finish(engine) }
    }

    @Test fun terminalDisconnectDuringReconnectIsNotRetried() {
        val calls = AtomicInteger()
        val repository = object : CallRepository {
            override suspend fun openCall(conferenceId: String): CallSignaling {
                calls.incrementAndGet()
                throw com.meetspace.core.data.CallDisconnected(false)
            }
        }
        val engine = CallEngine(InstrumentationRegistry.getInstrumentation().targetContext, repository, unavailable(MeetingsRepository::class.java))
        try {
            actor(engine) {
                state(engine).value = CallState(phase = CallPhase.CONNECTED, conferenceId = meeting.id)
                setField(engine, "wanted", true)
            }
            engine.reconnectMeeting()
            assertTrue(waitUntil(5_000) { calls.get() > 0 })
            actor(engine) { assertEquals(CallPhase.FAILED, engine.state.value.phase) }
            assertEquals(1, calls.get())
        } finally { finish(engine) }
    }

    @Test fun cameraDisconnectStopsOnlyItsOwnCaptureAndPreservesTheCall() {
        val engine = newEngine(unavailable(MeetingsRepository::class.java))
        val capture = OwnedCapture()
        val next = OwnedCapture()
        try {
            val events = CallEngine::class.java.declaredClasses.single { it.simpleName == "CameraEvents" }
                .getDeclaredConstructor(CallEngine::class.java).apply { isAccessible = true }
                .newInstance(engine) as CameraVideoCapturer.CameraEventsHandler
            actor(engine) {
                state(engine).value = CallState(phase = CallPhase.CONNECTED, conferenceId = meeting.id, camera = true, microphone = true)
                setField(engine, "cameraCapture", capture)
                setField(engine, "cameraEvents", events)
            }
            events.onCameraClosed()
            actor(engine) { assertFalse(capture.stopped.get()) }
            events.onCameraDisconnected()
            actor(engine) {
                assertTrue(capture.stopped.get())
                assertNull(field<Any?>(engine, "cameraCapture"))
                assertFalse(engine.state.value.camera)
                assertTrue(engine.state.value.microphone)
                assertEquals(CallPhase.CONNECTED, engine.state.value.phase)
                assertNotNull(engine.state.value.error)
                setField(engine, "cameraCapture", next)
                state(engine).value = engine.state.value.copy(camera = true, error = null)
            }
            events.onCameraError("late")
            events.onCameraFreezed("late")
            engine.camera(false, expectedDirectCallId = meeting.id)
            engine.camera(false, expectedConferenceId = "previous")
            actor(engine) {
                assertFalse(next.stopped.get())
                assertTrue(engine.state.value.camera)
                assertNull(engine.state.value.error)
            }
        } finally { finish(engine) }
    }

    private class OwnedCapture : VideoCapturer {
        val stopped = AtomicBoolean()
        override fun initialize(helper: SurfaceTextureHelper?, context: Context?, observer: CapturerObserver?) = Unit
        override fun startCapture(width: Int, height: Int, framerate: Int) = throw AssertionError("This test never starts hardware capture")
        override fun stopCapture() { stopped.set(true) }
        override fun changeCaptureFormat(width: Int, height: Int, framerate: Int) = Unit
        override fun dispose() { stopped.set(true) }
        override fun isScreencast() = false
    }

    private class IdleSignaling : CallSignaling {
        val closed = AtomicBoolean()
        override val iceConfiguration = """{"iceServers":[]}"""
        override val messages = Channel<String>(1)
        override fun send(envelope: String) = true
        override suspend fun presence(connectionId: String, sequence: Long, microphone: Boolean, camera: Boolean, screen: Boolean) = Unit
        override fun close() { closed.set(true); messages.close() }
    }

    private fun newEngine(meetings: MeetingsRepository) = CallEngine(
        InstrumentationRegistry.getInstrumentation().targetContext, unavailable(CallRepository::class.java), meetings)
    private fun finish(engine: CallEngine) {
        engine.leave(updateMembership = false)
        try { actor(engine) { assertEquals(CallPhase.IDLE, engine.state.value.phase) } }
        finally { field<CoroutineScope>(engine, "scope").cancel(); field<ExecutorCoroutineDispatcher>(engine, "dispatcher").close() }
    }
    private fun waitUntil(timeout: Long, condition: () -> Boolean): Boolean {
        val end = SystemClock.elapsedRealtime() + timeout
        while (!condition() && SystemClock.elapsedRealtime() < end) SystemClock.sleep(10)
        return condition()
    }
    private fun enqueue(engine: CallEngine, command: suspend () -> Unit) {
        CallEngine::class.java.declaredMethods.single { it.name == "enqueue" }.apply { isAccessible = true }.invoke(engine, command)
    }
    private fun <T> actor(engine: CallEngine, operation: () -> T): T {
        val result = CompletableDeferred<T>()
        enqueue(engine) { try { result.complete(operation()) } catch (failure: Throwable) { result.completeExceptionally(failure) } }
        return runBlocking { withTimeout(10_000) { result.await() } }
    }
    @Suppress("UNCHECKED_CAST")
    private fun state(engine: CallEngine): MutableStateFlow<CallState> = field(engine, "mutable")
    @Suppress("UNCHECKED_CAST")
    private fun <T> field(engine: CallEngine, name: String): T = CallEngine::class.java.getDeclaredField(name).apply { isAccessible = true }.get(engine) as T
    private fun setField(engine: CallEngine, name: String, value: Any) { CallEngine::class.java.getDeclaredField(name).apply { isAccessible = true }.set(engine, value) }
    @Suppress("UNCHECKED_CAST")
    private fun <T> unavailable(type: Class<T>): T = Proxy.newProxyInstance(type.classLoader, arrayOf(type)) { _, method, _ ->
        throw IllegalStateException("Offline test does not provide ${method.name}")
    } as T
    private companion object {
        val meeting = Meeting("77777777-7777-4777-8777-777777777777", "owner", "Offline lifecycle", "", "", "active", Instant.EPOCH, Instant.EPOCH)
    }
}
