package com.meetspace.core.media

import org.junit.Assert.*
import org.junit.Test

class EncryptedMeetingTest {
    @Test fun `browser handoff contains only origin and meeting id`() {
        val id = "77777777-7777-4777-a777-777777777777"
        assertEquals("https://team.example:8443/meetings/$id/join", encryptedMeetingURL("https://team.example:8443", id))
        assertNull(encryptedMeetingURL("https://team.example", "$id?token=forbidden"))
        for (invalid in listOf("http://team.example", "https://u@team.example", "https://team.example?token=forbidden"))
            assertNull(encryptedMeetingURL(invalid, id))
    }
}
