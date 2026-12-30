package com.meetspace.core.data

import java.util.Base64
import java.util.UUID
import org.junit.Assert.*
import org.junit.Test

class PairingLinkTest {
    private val now = 1_800_000_000_000L
    private val origin = "https://meet.example.org:8443"
    private val pin = Base64.getEncoder().encodeToString(ByteArray(32))
    private fun payload(expires: Long = now + 60_000, key: String = pin): String =
        Base64.getEncoder().encodeToString("""[1,"${UUID.randomUUID()}",$expires,"$key"]""".toByteArray())

    @Test fun acceptsOnlyTheIntendedOriginDirectionAndShortLivedCode() {
        val invite = "$origin/login#ms-invite=" + payload()
        val request = "$origin/app/settings#ms-request=" + payload()
        assertEquals(origin, PairingLink.origin(invite, now = now))
        assertEquals(origin, PairingLink.origin(request, origin, now))
        for (invalid in listOf(request, invite.replace("https:", "http:"), invite.replace("meet.", "a@meet."),
            invite.replace("/login", "/other/../login"), invite + "?", invite + "#", invite + "\n",
            "$origin/login#ms-invite=" + payload(now - 1), "$origin/login#ms-invite=" + payload(now + 300_001),
            "$origin/login#ms-invite=" + payload(key="AA=="))) {
            assertTrue(runCatching { PairingLink.origin(invalid, now = now) }.isFailure)
        }
        assertTrue(runCatching { PairingLink.origin(request, "https://other.example.org", now) }.isFailure)
        assertTrue(runCatching { PairingLink.origin(invite, origin, now) }.isFailure)
    }

    @Test fun engineCannotSendCredentialsToPublicOrUnrelatedEndpoints() {
        assertTrue(SecureTransport.allowedPath("/auth/qr/preview", "POST", true))
        assertTrue(SecureTransport.allowedPath("/auth/qr/approve", "POST", false))
        assertTrue(SecureTransport.allowedPath("/conversations?limit=50&before=foo%2F", "GET", false))
        assertTrue(SecureTransport.allowedPath("/e2ee/sync/history/"+UUID.randomUUID(), "PUT", false))
        assertFalse(SecureTransport.allowedPath("/auth/qr/finish", "POST", false))
        assertFalse(SecureTransport.allowedPath("/auth/qr/request", "POST", true))
        for (path in listOf("/auth/login","/conversations/../auth/me","//host.example","/e2ee/%2e%2e/auth/me","/e2ee/item#frag","https://bad.example/e2ee/devices"))
            assertFalse(SecureTransport.allowedPath(path, "GET", false))
    }
}
