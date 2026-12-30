package com.meetspace.core.media

import org.webrtc.EglBase
import org.webrtc.VideoSink
import org.webrtc.VideoTrack

enum class CallPhase { IDLE, PREJOIN, CONNECTING, CONNECTED, RECONNECTING, FAILED, LEAVING }
data class CallParticipant(val id: String, val name: String, val online: Boolean, val microphone: Boolean, val camera: Boolean,
    val microphoneBlocked: Boolean = false)
data class CallVideo(val id: String, val participantId: String, val screen: Boolean, val feed: VideoFeed)
data class CallDiagnostics(val relay: Boolean = false, val receivedBytes: Long = 0, val decodedFrames: Long = 0, val sentBytes: Long = 0, val receivedAudioBytes: Long = 0, val receivedVideoBytes: Long = 0,
    val screenFramesEncoded: Long = 0, val screenEncodedFps: Double? = null)
data class AudioRoute(val id: Int, val name: String, val selected: Boolean)
data class CallState(
    val phase: CallPhase = CallPhase.IDLE,
    val conferenceId: String = "", val title: String = "", val participantId: String = "",
    val status: String = "", val error: String? = null,
    val microphone: Boolean = false, val camera: Boolean = false, val sharing: Boolean = false,
    val microphoneBlocked: Boolean = false, val cameraBlocked: Boolean = false, val screenBlocked: Boolean = false,
    val localVideo: VideoFeed? = null, val localScreen: VideoFeed? = null,
    val participants: List<CallParticipant> = emptyList(), val videos: List<CallVideo> = emptyList(),
    val routes: List<AudioRoute> = emptyList(), val diagnostics: CallDiagnostics = CallDiagnostics(),
    // Events invalidate REST projections; untrusted socket message bodies never enter the UI.
    val discussionRevision: Long = 0, val recordingRevision: Long = 0,
    val directCallId: String? = null,
    val encryptedMeetingURL: String? = null,
    val activeSpeakerIds: Set<String> = emptySet(),
    /** Fresh microphone RMS (0..1), separate from the longer-lived speaker highlight. */
    val microphoneLevels: Map<String, Float> = emptyMap(),
    /** Negotiated SFU microphone publications; presence may arrive later or omit media flags. */
    val receivedMicrophoneIds: Set<String> = emptySet(),
    /** Explicit media updates override an older publication until unmute or a new source. */
    val remoteMutedMicrophoneIds: Set<String> = emptySet(),
) {
    val visible: Boolean get() = phase != CallPhase.IDLE

    fun withoutTelemetry(): CallState =
        if (microphoneLevels.isEmpty() && diagnostics == CallDiagnostics()) this
        else copy(diagnostics = CallDiagnostics(), microphoneLevels = emptyMap())
    fun microphoneEnabled(id: String): Boolean = id.isNotBlank() &&
        if (id == participantId) microphone && !microphoneBlocked
        else participants.any { it.id == id && it.online && !it.microphoneBlocked && id !in remoteMutedMicrophoneIds &&
            (it.microphone || id in receivedMicrophoneIds) }
    fun canSpeak(id: String): Boolean = phase == CallPhase.CONNECTED && microphoneEnabled(id)
    fun isSpeaking(id: String): Boolean = id in activeSpeakerIds && canSpeak(id)
    fun microphoneLevel(id: String): Float = if (canSpeak(id))
        microphoneLevels[id]?.takeIf { it.isFinite() }?.coerceIn(0f, 1f) ?: 0f else 0f
}

/** Rendering never races a disposed native track during rotation, reconnect or leave. */
class VideoFeed internal constructor(private val track: VideoTrack, val eglContext: EglBase.Context) {
    private val sinks = mutableSetOf<VideoSink>()
    private var closed = false
    @Synchronized fun attach(sink: VideoSink) {
        if (closed || !sinks.add(sink)) return
        try {
            track.addSink(sink)
        } catch (error: Exception) {
            // The SDK records the sink before calling nativeAddSink.
            detach(sink)
            throw error
        }
    }
    @Synchronized fun detach(sink: VideoSink) {
        if (sinks.remove(sink)) removeSink(sink)
    }
    private fun removeSink(sink: VideoSink) {
        // A disposed SDK track cannot accept further JNI calls. Still release the other renderers.
        try { track.removeSink(sink) } catch (_: IllegalStateException) { }
    }
    @Synchronized internal fun close() {
        if (closed) return
        closed = true
        sinks.forEach(::removeSink)
        sinks.clear()
    }
}
