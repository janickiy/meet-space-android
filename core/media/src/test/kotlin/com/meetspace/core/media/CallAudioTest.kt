package com.meetspace.core.media

import android.media.AudioManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class CallAudioTest {
    @Test fun queuedFocusLossCannotPauseTheNextMeetingOrDirectCall() {
        var pauses = 0
        val callbacks = CallFocusCallbacks { pauses++ }
        val first = callbacks.open()
        first.onAudioFocusChange(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT)
        assertEquals(1, pauses)

        callbacks.close()
        first.onAudioFocusChange(AudioManager.AUDIOFOCUS_LOSS)
        val next = callbacks.open()
        first.onAudioFocusChange(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK)
        next.onAudioFocusChange(AudioManager.AUDIOFOCUS_GAIN)
        assertEquals(1, pauses)
        next.onAudioFocusChange(AudioManager.AUDIOFOCUS_LOSS)
        assertEquals(2, pauses)
    }

    @Test fun scoRequestsArePairedAcrossRepeatedSelectionsAndCalls() {
        val events = mutableListOf<String>()
        val sco = LegacySco({ events.add("start") }, { events.add("stop") })
        sco.request(false)
        repeat(2) {
            sco.request(true)
            sco.request(true)
            sco.request(false)
            sco.request(false)
        }
        assertEquals(listOf("start", "stop", "start", "stop"), events)
    }

    @Test fun deniedScoRequestsDoNotPoisonTheNextCall() {
        var starts = 0
        var stops = 0
        val sco = LegacySco(
            { if (++starts == 1) throw SecurityException() },
            { if (++stops == 1) throw SecurityException() },
        )
        assertThrows(SecurityException::class.java) { sco.request(true) }
        sco.request(false)
        assertEquals(0, stops)
        sco.request(true)
        assertThrows(SecurityException::class.java) { sco.request(false) }
        sco.request(true)
        sco.request(false)
        assertEquals(3, starts)
        assertEquals(2, stops)
    }
}
