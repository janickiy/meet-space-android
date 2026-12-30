package com.meetspace.core.data

import androidx.test.platform.app.InstrumentationRegistry
import com.meetspace.core.model.AppFailure
import java.util.Base64
import java.util.UUID
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

/** Runs the same local-only engine as the APK, with no network, server, or credentials. */
class AndroidSecureEngineTest {
    @Test fun enrolPersistPairAndEncryptOffline() = runBlocking {
        val engine = AndroidSecureEngine(InstrumentationRegistry.getInstrumentation().context)
        val server = "https://meet.example.test"
        val user = UUID.randomUUID().toString()
        val chat = UUID.randomUUID().toString()
        val file = UUID.randomUUID().toString()
        var device: JsonObject? = null
        val relay: EngineHttp = { request ->
            val route = request.string("path")
            val method = request.string("method")
            check(SecureTransport.allowedPath(route, method, request.flag("public")))
            val result = when (route) {
                "/auth/qr/start" -> buildJsonObject { put("nonce", UUID.randomUUID().toString()) }
                "/e2ee/devices" -> {
                    if (method == "POST") device = request["body"]!!.jsonObject
                    buildJsonObject {
                        put("rootKey", device?.string("rootKey").orEmpty())
                        putJsonArray("devices") {
                            device?.let { d -> add(buildJsonObject {
                                put("remaining", 20); put("userId", user)
                                listOf("deviceId","publicKey","certificate","label").forEach { put(it, d.string(it)) }
                            }) }
                        }
                    }
                }
                else -> throw IllegalStateException("Unexpected API route")
            }
            buildJsonObject { put("status",200); put("body",result) }
        }
        try {
            val empty = buildJsonObject {}
            val attempt = engine.call(server, "", "begin", empty, relay)
            assertEquals(server, PairingLink.origin(attempt.string("qr"), server))
            val first = engine.call(server, user, "bootstrap", empty, relay)
            assertTrue(first.flag("connected") && first.flag("canApprove"))
            engine.reset()
            val again = engine.call(server, user, "bootstrap", empty, relay)
            assertEquals(first.string("deviceId"), again.string("deviceId"))
            val invite = engine.call(server, user, "invite", empty, relay)
            assertEquals(server, PairingLink.origin(invite.string("qr")))
            val encoded = Base64.getEncoder().encodeToString(ByteArray(155_000) { 97 })
            val encrypted = engine.call(server, user, "sealFile", buildJsonObject {
                put("conversation", chat); put("id",file); put("filename","offline.txt")
                put("mimeType","text/plain"); put("data",encoded)
            }, relay)
            assertNotEquals(encoded, encrypted.string("data"))
            fun open(target: String) = buildJsonObject {
                put("conversation", target); put("data",encrypted.string("data")); put("encryptedFile",encrypted["encryptedFile"]!!)
            }
            assertTrue(engine.call(server,user,"openFile",open(chat),relay).string("data") == encoded)
            try {
                engine.call(server,user,"openFile",open(UUID.randomUUID().toString()),relay)
                fail("A substituted conversation was accepted")
            } catch (_: AppFailure) { }
        } finally { engine.reset() }
    }
}
