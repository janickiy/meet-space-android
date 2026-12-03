package com.meetspace.core.media

import org.junit.Assert.*
import org.junit.Test
import org.webrtc.EglBase
import org.webrtc.VideoSink
import org.webrtc.VideoTrack

class VideoFeedTest {
    // Override every SDK method used by VideoFeed. No JNI calls or native resources.
    private class Track : VideoTrack(1L) {
        val attached = mutableSetOf<VideoSink>()
        val removed = mutableListOf<VideoSink>()
        var failAdd = false
        var failRemove: VideoSink? = null

        override fun addSink(sink: VideoSink) {
            attached.add(sink)
            if (failAdd) error("Attach failed after retaining the sink")
        }

        override fun removeSink(sink: VideoSink) {
            removed.add(sink)
            attached.remove(sink)
            if (failRemove === sink) error("Detach failed")
        }
    }

    private val track = Track()
    private val feed = VideoFeed(track, EglBase.Context { 0L })
    private val first = VideoSink { }
    private val second = VideoSink { }

    @Test fun failedAttachRollsBackBothOwnersAndAllowsRetry() {
        track.failAdd = true
        assertThrows(IllegalStateException::class.java) { feed.attach(first) }
        assertTrue(track.attached.isEmpty())
        track.failAdd = false
        feed.attach(first)
        assertEquals(setOf(first), track.attached)
        feed.close()
        assertTrue(track.attached.isEmpty())
    }

    @Test fun failedDetachDoesNotStrandTheNextRendererOrReopenTheFeed() {
        feed.attach(first)
        feed.attach(second)
        track.failRemove = first
        feed.close()
        feed.detach(first)
        feed.close()
        feed.attach(first)
        assertEquals(listOf(first, second), track.removed)
        assertTrue(track.attached.isEmpty())
    }

    @Test fun rotationAndLateReleaseDetachEachRendererOnce() {
        feed.attach(first)
        feed.attach(first)
        feed.detach(first)
        feed.attach(second)
        feed.close()
        feed.detach(second)
        feed.attach(first)
        assertEquals(listOf(first, second), track.removed)
        assertTrue(track.attached.isEmpty())
    }
}
