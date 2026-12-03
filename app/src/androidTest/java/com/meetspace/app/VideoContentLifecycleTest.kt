package com.meetspace.app

import androidx.activity.ComponentActivity
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import com.meetspace.app.ui.VideoContent
import com.meetspace.core.media.VideoFeed
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.webrtc.EglBase
import org.webrtc.PeerConnectionFactory
import org.webrtc.SurfaceViewRenderer
import org.webrtc.VideoTrack

/** A real EGL renderer and SDK track, with no camera, microphone or network. */
class VideoContentLifecycleTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test fun replacingTheViewAndLeavingCompositionDetachItsRenderer() {
        PeerConnectionFactory.initialize(PeerConnectionFactory.InitializationOptions
            .builder(compose.activity.applicationContext).createInitializationOptions())
        val egl = EglBase.create()
        try {
            val factory = PeerConnectionFactory.builder().createPeerConnectionFactory()
            try {
                val source = factory.createVideoSource(false)
                try {
                    val track = factory.createVideoTrack("renderer-lifecycle", source)
                    try {
                        checkRenderers(track, egl.eglBaseContext)
                    } finally { track.dispose() }
                } finally { source.dispose() }
            } finally { factory.dispose() }
        } finally { egl.release() }
    }

    private fun checkRenderers(track: VideoTrack, context: EglBase.Context) {
        // The production constructor is internal to :core:media. Keep the test seam out of its API.
        val feed = VideoFeed::class.java.getDeclaredConstructor(VideoTrack::class.java, EglBase.Context::class.java)
            .newInstance(track, context)
        val sinks = VideoFeed::class.java.getDeclaredField("sinks").apply { isAccessible = true }
        fun attached() = synchronized(feed) { (sinks.get(feed) as Set<*>).toList() }
        var visible by mutableStateOf(true)
        var fit by mutableStateOf(false)
        compose.setContent { if (visible) VideoContent(feed, fit) }
        try {
            val first = compose.runOnIdle { attached().single() as SurfaceViewRenderer }
            compose.runOnIdle { fit = true }
            compose.runOnIdle {
                assertNotSame(first, attached().single())
                assertFalse(first.isAttachedToWindow)
            }
        } finally {
            compose.runOnIdle { visible = false }
            compose.waitForIdle()
        }
        assertTrue("The track still owns a renderer after removal", attached().isEmpty())
    }
}
