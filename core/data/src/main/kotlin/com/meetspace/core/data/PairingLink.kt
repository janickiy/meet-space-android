package com.meetspace.core.data

import com.meetspace.core.model.AppFailure
import com.meetspace.core.model.FailureKind
import java.util.Base64
import kotlinx.serialization.json.*

/** Only canonical public MeetSpace QR fragments may select a server. Parsing performs no I/O. */
object PairingLink {
    private val id = Regex("[0-9a-f]{8}-(?:[0-9a-f]{4}-){3}[0-9a-f]{12}")
    private fun invalid(): Nothing = throw AppFailure(
        FailureKind.VALIDATION, "Код не подходит или срок действия истёк. Покажите новый QR-код MeetSpace.")
    private fun decode(s: String): ByteArray = Base64.getDecoder().decode(s).also {
        if (Base64.getEncoder().encodeToString(it) != s) invalid()
    }
    fun origin(link: String, trustedOrigin: String? = null, now: Long = System.currentTimeMillis()): String {
        if (link.length !in 1..1024 || !link.startsWith("https://")) invalid()
        val path = if (trustedOrigin == null) "/login#ms-invite=" else "/app/settings#ms-request="
        val origin = ServerOrigin.normalize(link.substringBefore(path))
        if (trustedOrigin != null && trustedOrigin != origin) {
            throw AppFailure(FailureKind.INVALID_URL, "Этот QR-код относится к другому серверу MeetSpace.")
        }
        if (!link.startsWith(origin + path)) invalid()
        try {
            val fields = wireJson.parseToJsonElement(decode(link.removePrefix(origin + path)).decodeToString(throwOnInvalidSequence = true)).jsonArray
            if (fields.size != 4 || fields[0] != JsonPrimitive(1)) invalid()
            if (!fields[1].jsonPrimitive.isString || !id.matches(fields[1].jsonPrimitive.content)) invalid()
            val expires = fields[2].jsonPrimitive
            if (expires.isString || expires.long !in now + 1..now + 300_000) invalid()
            if (!fields[3].jsonPrimitive.isString || decode(fields[3].jsonPrimitive.content).size != 32) invalid()
        } catch (_: IllegalArgumentException) { invalid() }
        catch (_: java.nio.charset.CharacterCodingException) { invalid() }
        return origin
    }
}
