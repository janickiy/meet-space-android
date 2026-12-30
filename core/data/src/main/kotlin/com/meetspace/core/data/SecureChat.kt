package com.meetspace.core.data

import com.meetspace.core.data.MessagingApi.Companion.inputId
import com.meetspace.core.data.MessagingApi.Companion.input
import com.meetspace.core.data.MessagingApi.Companion.fileInput
import com.meetspace.core.data.MessagingApi.Companion.inputText
import com.meetspace.core.data.MessagingApi.Companion.fields
import com.meetspace.core.data.MessagingApi.Companion.message
import com.meetspace.core.data.MessagingApi.Companion.attachment
import com.meetspace.core.data.MessagingApi.Companion.item
import com.meetspace.core.data.MessagingApi.Companion.items
import com.meetspace.core.data.MessagingApi.Companion.id
import com.meetspace.core.data.MessagingApi.Companion.path
import com.meetspace.core.data.MessagingApi.Companion.optionalText
import com.meetspace.core.model.*
import java.util.Base64
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*

/** Created inside a serialized repository operation, never reused across sessions. */
internal class SecureChat(
    private val engine: SecureEngine,
    private val api: MeetSpaceApi,
    private val messaging: MessagingApi,
    private val scope: SessionScope,
    private val token: String,
) {
    private val origin = scope.origin
    private suspend fun call(op: String, data: JsonObject): JsonObject =
        engine.call(origin, scope.accountId, op, data, SecureTransport(api, origin, scope.accountId, token)::exchange)

    /** Recheck before any operation that could disclose plaintext, including filenames and search terms. */
    suspend fun enabled(id: String): Boolean {
        inputId(id)
        if (engine.protected(scope, id, false)) return true
        val current = messaging.conversation(origin, token, id)
        return engine.protected(scope, id, current.e2eeEnabled)
    }

    suspend fun requirePlain(id: String) {
        if (enabled(id)) throw AppFailure(FailureKind.FORBIDDEN,
            "Эта операция недоступна для зашифрованной переписки. Данные не отправлены.")
    }

    suspend fun restore(id: String, rows: List<JsonObject>): List<JsonObject> {
        val encrypted = rows.any { it["ciphertext"] !in listOf(null, JsonNull) || it["e2eeSessionId"] !in listOf(null, JsonNull) }
        if (!encrypted && rows.none { it["deletedAt"] !in listOf(null, JsonNull) }) return rows
        if (!engine.protected(scope, id, encrypted)) return rows
        val result = call("decrypt", buildJsonObject {
            put("conversation", id); put("items", JsonArray(rows))
        }).items(rows.size)
        if (rows.size != result.size || rows.indices.any { rows[it].id() != result[it].id() }) throw InvalidContract()
        return result
    }

    suspend fun clearThrough(id: String, cutoff: Long) {
        if (cutoff > 0) call("clearHistory", fields("conversation" to inputId(id), "cutoff" to cutoff))
    }

    suspend fun send(id: String, input: ChatMessageInput): ChatMessage {
        val data = MessagingApi.messagePayload(input)
        val frame = buildJsonObject {
            put("conversation", id)
            data.forEach { (key, value) -> if (key != "attachmentIds") put(key, value) }
            putJsonArray("attachments") {
                input.attachmentIds.forEach { add(fields("id" to it)) }
            }
        }
        return message(call("send", frame).item(), id, true)
    }

    private suspend fun original(id: String, messageId: String): JsonObject {
        val page = messaging.request(origin, token, path(id) + listOf("messages", inputId(messageId), "context"))
        val row = page.items(100).singleOrNull { it.id() == messageId } ?: throw InvalidContract()
        if (row.id("conversationId") != id || row.optionalText("ciphertext", 256 * 1024).isNullOrEmpty())
            throw AppFailure(FailureKind.FORBIDDEN, "Для этой операции нужен исходный зашифрованный текст.")
        return restore(id, listOf(row)).single().also {
            if (it.flag("e2eeLocked")) throw AppFailure(FailureKind.FORBIDDEN, "Подключите устройство и синхронизируйте историю.")
        }
    }

    suspend fun edit(id: String, messageId: String, text: String): ChatMessage {
        val previous = original(id, messageId)
        if (previous.id("senderId") != scope.accountId) throw InvalidContract()
        val result = call("send", buildJsonObject {
            put("conversation", id); put("editing", previous)
            put("text", inputText(text, 4000, multiline = true))
        }).item()
        return message(result, id, true).also {
            if (it.id != messageId || it.senderId != scope.accountId || it.clientRequestId != previous.id("clientRequestId"))
                throw InvalidContract()
        }
    }

    suspend fun upload(id: String, filename: String, mimeType: String, bytes: ByteArray, requestId: String): ChatAttachment {
        inputId(requestId)
        val (name, type) = fileInput(filename, mimeType, bytes.size)
        if (bytes.size > MessagingApi.MAX_FILE_BYTES - 16) input()
        var sealedId: String? = null
        try {
            // Each attempt seals with fresh randomness. A lost acknowledgement must not reuse
            // an upload id whose ciphertext and checksum have already been committed.
            val item = messaging.upload(origin, token, id, name, type, bytes, java.util.UUID.randomUUID().toString()) { attachmentId ->
                sealedId = attachmentId
                val result = call("sealFile", fields("conversation" to id, "id" to attachmentId,
                    "filename" to name, "mimeType" to type, "data" to Base64.getEncoder().encodeToString(bytes)))
                Base64.getDecoder().decode(result.string("data")).also {
                    if (it.size != bytes.size + 16) throw InvalidContract()
                }
            }
            return item.copy(filename = name, mimeType = type, size = bytes.size.toLong(), encrypted = true)
        } catch (e: Exception) {
            sealedId?.let { attachmentId ->
                withContext(NonCancellable) {
                    try { call("discardFile", fields("conversation" to id, "id" to attachmentId)) }
                    catch (_: Exception) { /* Only a local encrypted draft remains. Never fall back to plaintext. */ }
                }
            }
            throw e
        }
    }

    suspend fun download(id: String, file: ChatAttachment): ByteArray {
        val original = original(id, file.messageId ?: throw InvalidContract())
        val attachment = original["attachments"]?.jsonArray?.map { it.jsonObject }?.singleOrNull { it.id() == file.id }
            ?: throw InvalidContract()
        val meta = attachment["encryptedFile"]?.jsonObject ?: throw InvalidContract()
        if (MessagingApi.attachment(attachment, id, true) != file) throw InvalidContract()
        val opaque = file.copy(filename = "encrypted.bin", mimeType = "application/octet-stream", size = file.size + 16)
        val data = messaging.download(origin, token, id, opaque)
        val result = call("openFile", buildJsonObject {
            put("conversation", id); put("encryptedFile", meta)
            put("data", Base64.getEncoder().encodeToString(data))
        })
        return Base64.getDecoder().decode(result.string("data")).also {
            if (it.size.toLong() != file.size) throw InvalidContract()
        }
    }
}
