package com.meetspace.core.data

import com.meetspace.core.model.*
import com.meetspace.core.data.MessagingApi.Companion.fields
import com.meetspace.core.data.MessagingApi.Companion.inputId
import com.meetspace.core.data.MessagingApi.Companion.inputText
import com.meetspace.core.data.MessagingApi.Companion.input
import com.meetspace.core.data.MessagingApi.Companion.path
import com.meetspace.core.data.MessagingApi.Companion.items
import com.meetspace.core.data.MessagingApi.Companion.item
import com.meetspace.core.data.MessagingApi.Companion.id
import com.meetspace.core.data.MessagingApi.Companion.bool
import com.meetspace.core.data.MessagingApi.Companion.text
import java.time.Instant
import java.io.IOException
import java.io.InterruptedIOException
import java.util.Locale
import java.util.UUID
import java.util.concurrent.atomic.AtomicReference
import javax.net.ssl.SSLException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*

/** Serial operations ensure that a completed switch cannot receive an older origin's result. */
internal class DefaultFoundationRepository(
    private val preferences: ProfileStore,
    private val credentials: CredentialStore,
    private val api: MeetSpaceApi,
    private val secureEngine: SecureEngine? = null,
) : FoundationRepository, DeviceLinkRepository, MeetingsRepository, CallRepository, MessagingRepository, RecordingsRepository, MeetingChatRepository, DirectCallsRepository {
    private val mutex = Mutex()
    private val mutableState = MutableStateFlow(RepositoryState())
    override val state = mutableState.asStateFlow()
    private var initialized = false
    @Volatile private var active: AuthContext? = null
    private val meetingsApi = MeetingsApi(api)
    // The repository lives for the whole process. A channel can close on an OkHttp thread
    // before registration or after a replacement has already been installed.
    private val call = AtomicReference<ScopedCallSignaling?>()

    private val messagingApi = MessagingApi(api)
    private val directCallsApi = DirectCallsApi(messagingApi)
    private val meetingChatApi = MeetingChatApi(api, messagingApi)
    private val userEvents = AtomicReference<ScopedUserEvents?>()
    private val recordingsApi = RecordingsApi(api)
    private val recordingLeases = linkedSetOf<ScopedRecordingAccess>()

    override suspend fun meetingMessages(conferenceId: String, cursor: String?, limit: Int) = meetingOperation(true) {
        meetingChatApi.list(it.scope.origin, it.token, conferenceId, cursor, limit)
    }
    override suspend fun sendMeetingMessage(conferenceId: String, input: ChatMessageInput) = meetingOperation(false) {
        meetingChatApi.send(it.scope.origin, it.token, conferenceId, input).also { message ->
            if (message.clientRequestId != input.clientRequestId || message.senderId != it.scope.accountId) throw InvalidContract()
        }
    }
    override suspend fun meetingChatReadState(conferenceId: String) = meetingOperation(true) {
        meetingChatApi.read(it.scope.origin, it.token, conferenceId)
    }
    override suspend fun markMeetingChatRead(conferenceId: String, messageId: String) = meetingOperation(false) {
        meetingChatApi.read(it.scope.origin, it.token, conferenceId, messageId)
    }
    override suspend fun uploadMeetingAttachment(conferenceId: String, filename: String, mimeType: String,
        bytes: ByteArray, clientRequestId: String) = meetingOperation(false) {
        meetingChatApi.upload(it.scope.origin, it.token, it.scope.accountId, conferenceId, filename, mimeType, bytes, clientRequestId)
    }
    override suspend fun downloadMeetingAttachment(conferenceId: String, attachment: MeetingChatAttachment) = meetingOperation(true) {
        meetingChatApi.download(it.scope.origin, it.token, conferenceId, attachment)
    }

    override suspend fun startRecording(conferenceId: String, mode: String) = meetingOperation(false) {
        recordingsApi.start(it.scope.origin, it.token, conferenceId, mode).also { recording ->
            if (recording.requestedBy != it.scope.accountId) throw InvalidContract()
        }
    }
    override suspend fun stopRecording(conferenceId: String, recordingId: String) = meetingOperation(false) {
        recordingsApi.stop(it.scope.origin, it.token, conferenceId, recordingId)
    }

    override suspend fun recordings(conferenceId: String, offset: Int, limit: Int) = meetingOperation(true) {
        recordingsApi.list(it.scope.origin, it.token, conferenceId, offset, limit)
    }
    override suspend fun recordingLibrary(cursor: String?, limit: Int) = meetingOperation(true) {
        recordingsApi.library(it.scope.origin, it.token, cursor, limit)
    }
    override suspend fun recording(conferenceId: String, recordingId: String) = meetingOperation(true) {
        recordingsApi.read(it.scope.origin, it.token, conferenceId, recordingId).recording
    }
    override suspend fun deleteRecording(conferenceId: String, recordingId: String) { meetingOperation(false) {
        recordingsApi.delete(it.scope.origin, it.token, conferenceId, recordingId)
        val deletedLeases = synchronized(recordingLeases) {
            recordingLeases.filter { lease -> lease.conferenceId == conferenceId && lease.recordingId == recordingId }
        }
        deletedLeases.forEach { it.close() }
    } }
    override suspend fun recordingAccess(conferenceId: String, recordingId: String, fileId: String): RecordingAccess = sessionOperation(true) {
        RecordingsApi.fileId(fileId)
        val card = recordingsApi.read(it.scope.origin, it.token, conferenceId, recordingId)
        val file = card.recording.files.firstOrNull { item -> item.id == fileId && item.available }
        val url = card.urls[fileId]
        if (card.recording.status !in setOf("ready", "partial_ready") || file == null || url == null) {
            throw AppFailure(FailureKind.NOT_FOUND, "Файл записи пока недоступен.")
        }
        val lease = ScopedRecordingAccess(conferenceId, recordingId, file, url, api.recordingClient()) { ended ->
            synchronized(recordingLeases) { recordingLeases.remove(ended) }
        }
        val old = synchronized(recordingLeases) {
            val previous = recordingLeases.firstOrNull().takeIf { recordingLeases.size >= 8 }
            if (previous != null) recordingLeases.remove(previous)
            recordingLeases.add(lease)
            previous
        }
        old?.close()
        lease
    }
    override suspend fun recordingTranscript(conferenceId: String, recordingId: String) = meetingOperation(true) {
        recordingsApi.transcript(it.scope.origin, it.token, conferenceId, recordingId)
    }
    override suspend fun recordingSegments(conferenceId: String, recordingId: String, offset: Int, limit: Int) = meetingOperation(true) {
        recordingsApi.segments(it.scope.origin, it.token, conferenceId, recordingId, offset, limit)
    }
    override suspend fun recordingSummary(conferenceId: String, recordingId: String) = meetingOperation(true) {
        recordingsApi.summary(it.scope.origin, it.token, conferenceId, recordingId)
    }

    private fun AuthContext.secureChat() = secureEngine?.let { SecureChat(it, api, messagingApi, scope, token) }

    private fun AuthContext.observe(chat: ChatConversation): ChatConversation {
        val pinned = secureEngine?.protected(scope, chat.id, chat.e2eeEnabled) ?: chat.e2eeEnabled
        return if (pinned == chat.e2eeEnabled) chat else chat.copy(e2eeEnabled = true)
    }

    override suspend fun conversations(query: ChatQuery) = meetingOperation(true) { context ->
        val page = messagingApi.conversations(context.scope.origin, context.token, query)
        page.copy(items = page.items.map { context.observe(it) })
    }
    override suspend fun conversation(id: String) = meetingOperation(true) { context ->
        val chat = context.observe(messagingApi.conversation(context.scope.origin, context.token, id))
        if (chat.e2eeEnabled) context.secureChat()?.clearThrough(id, chat.historyClearedThrough)
        chat
    }
    override suspend fun contactProfile(id: String, userId: String) = meetingOperation(true) {
        messagingApi.contactProfile(it.scope.origin, it.token, id, userId)
    }
    override suspend fun conversationMaterials(id: String, kind: ChatMaterialKind, cursor: String?) = meetingOperation(true) {
        messagingApi.conversationMaterials(it.scope.origin, it.token, id, kind, cursor)
    }
    override suspend fun searchPeers(search: String) = meetingOperation(true) { messagingApi.peers(it.scope.origin, it.token, search) }
    override suspend fun createDirect(peerId: String) = meetingOperation(false) {
        it.observe(messagingApi.mutateConversation(it.scope.origin, it.token, listOf("conversations", "direct"), "POST", fields("userId" to inputId(peerId))))
    }
    override suspend fun createGroup(name: String, description: String, memberIds: List<String>, clientRequestId: String) = meetingOperation(false) {
        validateMembers(memberIds)
        it.observe(messagingApi.mutateConversation(it.scope.origin, it.token, listOf("conversations", "group"), "POST",
            fields("name" to inputText(name, 50, true), "description" to inputText(description, 200, multiline = true),
                "memberIds" to memberIds, "clientRequestId" to inputId(clientRequestId))))
    }
    override suspend fun updateGroup(id: String, name: String, description: String) = meetingOperation(false) {
        messagingApi.mutateConversation(it.scope.origin, it.token, path(id), "PATCH",
            fields("name" to inputText(name, 50, true), "description" to inputText(description, 200, multiline = true)), id)
    }
    override suspend fun groupAvatar(id: String) = meetingOperation(true) {
        api.avatar(it.scope.origin, path(id) + listOf("avatar", "content"), it.token)
    }
    override suspend fun putGroupAvatar(id: String, mimeType: String, bytes: ByteArray) = meetingOperation(false) {
        val result = MessagingApi.conversation(MessagingApi.parse(api.uploadAvatar(it.scope.origin,
            path(id) + "avatar", it.token, mimeType, bytes)).item())
        if (result.id != id || result.type != "group" || result.avatarVersion == null) throw InvalidContract()
        result
    }
    override suspend fun deleteGroupAvatar(id: String) = meetingOperation(false) {
        messagingApi.mutateConversation(it.scope.origin, it.token, path(id) + "avatar", "DELETE", null, id).also { result ->
            if (result.type != "group" || result.avatarVersion != null) throw InvalidContract()
        }
    }
    override suspend fun groupMembers(id: String) = meetingOperation(true) { messagingApi.members(it.scope.origin, it.token, id) }
    override suspend fun addGroupMembers(id: String, userIds: List<String>) = meetingOperation(false) {
        validateMembers(userIds)
        messagingApi.mutateConversation(it.scope.origin, it.token, path(id) + "members", "POST", fields("userIds" to userIds), id)
    }
    override suspend fun removeGroupMember(id: String, userId: String) = meetingOperation(false) {
        messagingApi.mutateConversation(it.scope.origin, it.token, path(id) + listOf("members", inputId(userId)), "DELETE", null, id)
    }
    override suspend fun changeGroupRole(id: String, userId: String, role: String) = meetingOperation(false) {
        if (role !in setOf("admin", "member")) input()
        messagingApi.mutateConversation(it.scope.origin, it.token, path(id) + listOf("members", inputId(userId)), "PATCH", fields("role" to role), id)
    }
    override suspend fun transferGroupOwnership(id: String, userId: String) = meetingOperation(false) {
        messagingApi.mutateConversation(it.scope.origin, it.token, path(id) + "ownership", "POST", fields("userId" to inputId(userId)), id)
    }
    override suspend fun leaveGroup(id: String) { meetingOperation(false) { messagingApi.request(it.scope.origin, it.token, path(id) + "leave", "POST") } }
    override suspend fun deleteGroup(id: String) { meetingOperation(false) { messagingApi.request(it.scope.origin, it.token, path(id), "DELETE") } }
    override suspend fun setConversationNotifications(id: String, enabled: Boolean) = meetingOperation(false) {
        messagingApi.mutateConversation(it.scope.origin, it.token, path(id) + "preferences", "PATCH", fields("notificationsEnabled" to enabled), id)
    }
    override suspend fun messages(id: String, cursor: String?) = meetingOperation(true) { messagingApi.messages(it.scope.origin, it.token, id, cursor, it.secureChat()) }
    override suspend fun searchMessages(id: String, query: String, cursor: String?) = meetingOperation(true) {
        it.secureChat()?.requirePlain(id)
        val q = inputText(query, 200, true)
        messagingApi.messagePage(it.scope.origin, it.token, id, listOf("messages", "search"),
            mapOf("q" to q, "limit" to "20") + (cursor?.let { mapOf("before" to it) } ?: emptyMap()))
    }
    override suspend fun messageContext(id: String, messageId: String) = meetingOperation(true) {
        messagingApi.messagePage(it.scope.origin, it.token, id, listOf("messages", inputId(messageId), "context"), secure = it.secureChat())
    }
    override suspend fun messagePins(id: String, cursor: String?) = meetingOperation(true) {
        messagingApi.messagePage(it.scope.origin, it.token, id, listOf("pins"), mapOf("limit" to "50") + (cursor?.let { mapOf("before" to it) } ?: emptyMap()), it.secureChat())
    }
    override suspend fun pinMessage(id: String, messageId: String, pinned: Boolean) { meetingOperation(false) {
        messagingApi.request(it.scope.origin, it.token, path(id) + listOf("pins", inputId(messageId)), if (pinned) "PUT" else "DELETE")
    } }
    override suspend fun clearConversation(id: String, hide: Boolean) { meetingOperation(false) {
        val response = messagingApi.request(it.scope.origin, it.token, path(id) + if (hide) "hide" else "clear-history", "POST")
        val chat = response["item"] as? JsonObject
        if (chat != null && chat.id() != id) throw InvalidContract()
        val cutoff = ((chat ?: response)["historyClearedThrough"] as? JsonPrimitive)?.longOrNull ?: 0L
        if (cutoff > 0) it.secureChat()?.clearThrough(id, cutoff)
    } }
    override suspend fun sendMessage(id: String, input: ChatMessageInput) = meetingOperation(false) {
        val secure = it.secureChat()
        val message = if (secure != null && secure.enabled(id)) secure.send(id, input)
            else messagingApi.mutateMessage(it.scope.origin, it.token, id, null, "POST", MessagingApi.messagePayload(input))
        message.also { result ->
            if (result.clientRequestId != input.clientRequestId || result.senderId != it.scope.accountId) throw InvalidContract()
        }
    }
    override suspend fun editMessage(id: String, messageId: String, text: String) = meetingOperation(false) {
        val secure = it.secureChat()
        if (secure != null && secure.enabled(id)) secure.edit(id, messageId, text)
        else messagingApi.mutateMessage(it.scope.origin, it.token, id, messageId, "PATCH", fields("text" to inputText(text, 4000, multiline = true)))
    }
    override suspend fun forwardMessages(id: String, sourceId: String, messageIds: List<String>, clientRequestId: String) = meetingOperation(false) {
        it.secureChat()?.let { chat -> chat.requirePlain(id); chat.requirePlain(sourceId) }
        messagingApi.forwardMessages(it.scope.origin, it.token, id, it.scope.accountId, sourceId, messageIds, clientRequestId)
    }
    override suspend fun deleteMessage(id: String, messageId: String) = meetingOperation(false) {
        messagingApi.mutateMessage(it.scope.origin, it.token, id, messageId, "DELETE")
    }
    override suspend fun markConversationRead(id: String, messageId: String) = meetingOperation(false) { messagingApi.read(it.scope.origin, it.token, id, messageId) }
    override suspend fun uploadAttachment(id: String, filename: String, mimeType: String, bytes: ByteArray, clientRequestId: String) = meetingOperation(false) {
        val secure = it.secureChat()
        if (secure != null && secure.enabled(id)) secure.upload(id, filename, mimeType, bytes, clientRequestId)
        else messagingApi.upload(it.scope.origin, it.token, id, filename, mimeType, bytes, clientRequestId)
    }
    override suspend fun downloadAttachment(id: String, attachment: ChatAttachment) = meetingOperation(true) {
        if (attachment.encrypted) (it.secureChat() ?: secureFailure()).download(id, attachment)
        else messagingApi.download(it.scope.origin, it.token, id, attachment)
    }
    override suspend fun folders() = meetingOperation(true) { messagingApi.folders(it.scope.origin, it.token) }
    override suspend fun foldersForMeeting(meetingId: String) = meetingOperation(true) {
        messagingApi.folders(it.scope.origin, it.token, mapOf("itemKind" to "conference", "itemId" to inputId(meetingId)))
    }
    override suspend fun createFolder(name: String) = meetingOperation(false) {
        messagingApi.mutateFolder(it.scope.origin, it.token, listOf("folders"), "POST", fields("name" to inputText(name, 50, true)))
    }
    override suspend fun renameFolder(id: String, name: String) = meetingOperation(false) {
        messagingApi.mutateFolder(it.scope.origin, it.token, listOf("folders", inputId(id)), "PATCH", fields("name" to inputText(name, 50, true)), id)
    }
    override suspend fun deleteFolder(id: String) { meetingOperation(false) { messagingApi.request(it.scope.origin, it.token, listOf("folders", inputId(id)), "DELETE") } }
    override suspend fun reorderFolders(ids: List<String>) = meetingOperation(false) {
        validateMembers(ids)
        messagingApi.request(it.scope.origin, it.token, listOf("folders", "order"), "PUT", fields("ids" to ids)).items(100).map(MessagingApi::folder)
    }
    override suspend fun folderItems(folderId: String?, query: FolderQuery) = meetingOperation(true) { messagingApi.folderItems(it.scope.origin, it.token, folderId, query) }
    override suspend fun setFolderItem(folderId: String, kind: String, itemId: String, included: Boolean) = meetingOperation(false) {
        if (kind !in setOf("conversation", "conference")) input()
        messagingApi.mutateFolder(it.scope.origin, it.token, listOf("folders", inputId(folderId), "items", kind, inputId(itemId)),
            if (included) "PUT" else "DELETE", expected = folderId)
    }
    override suspend fun peerPresence(id: String) = meetingOperation(true) {
        val value = messagingApi.request(it.scope.origin, it.token, path(id) + "peer-presence").item()
        if (value.id("conversationId") != id) throw InvalidContract()
        value.id("peerId"); value.bool("online")
    }
    override suspend fun notifications(cursor: String?) = meetingOperation(true) { messagingApi.notifications(it.scope.origin, it.token, it.scope.accountId, cursor) }
    override suspend fun readNotification(id: String) = meetingOperation(false) {
        val item = messagingApi.request(it.scope.origin, it.token, listOf("notifications", inputId(id), "read"), "POST").item()
        MessagingApi.notification(item, it.scope.accountId).also { result -> if (result.id != id) throw InvalidContract() }
    }
    override suspend fun notificationPreferences() = meetingOperation(true) { messagingApi.preferences(it.scope.origin, it.token) }
    override suspend fun saveNotificationPreferences(preferences: NotificationPreferences) = meetingOperation(false) { messagingApi.preferences(it.scope.origin, it.token, preferences) }
    override suspend fun integrationCapabilities() = meetingOperation(true) {
        val body = messagingApi.request(it.scope.origin, it.token, listOf("integrations", "capabilities"))
        IntegrationCapabilities(body.text("push", 20), body.text("email", 20), body.text("calendar", 20))
    }
    override suspend fun registerPushDevice(token: String) = meetingOperation(false) {
        if (token.isBlank() || token.length > 4096 || token.any(Char::isISOControl)) input()
        val item = messagingApi.request(it.scope.origin, it.token, listOf("notifications", "devices"), "POST",
            fields("platform" to "android", "token" to token)).item()
        PushDevice(item.id(), item.text("platform", 20), item.text("provider", 20))
    }
    override suspend fun revokePushDevice(id: String) { meetingOperation(false) {
        messagingApi.request(it.scope.origin, it.token, listOf("notifications", "devices", inputId(id)), "DELETE")
    } }
    override suspend fun openUserEvents(): UserEvents = sessionOperation(true) {
        val response = messagingApi.request(it.scope.origin, it.token, listOf("ws-ticket"), "POST")
        val ticket = response.text("ticket", 43)
        if (!ticket.matches(Regex("[A-Za-z0-9_-]{43}"))) throw InvalidContract()
        userEvents.getAndSet(null)?.close()
        ScopedUserEvents(api, it.scope.origin, ticket).also { events ->
            userEvents.set(events)
            events.onClosed { userEvents.compareAndSet(events, null) }
        }
    }
    private fun validateMembers(ids: List<String>) {
        if (ids.size > 100 || ids.distinct().size != ids.size) input()
        ids.forEach(::inputId)
    }

    override suspend fun startDirectCall(targetUserId: String, clientRequestId: String, clientId: String): DirectCall = meetingOperation(false) { context ->
        if (targetUserId == context.scope.accountId) throw AppFailure(FailureKind.VALIDATION, "Выберите другого пользователя для звонка.")
        checkDirectMediaSupport()
        scopedDirectCall(directCallsApi.start(context.scope.origin, context.token, targetUserId, clientRequestId, clientId), context)
            .also { if (it.callerUserId != context.scope.accountId) throw InvalidContract() }
    }
    override suspend fun activeDirectCall(): DirectCall? = meetingOperation(true) { context ->
        directCallsApi.active(context.scope.origin, context.token)?.let { scopedDirectCall(it, context) }
    }
    override suspend fun directCall(id: String): DirectCall = meetingOperation(true) { context ->
        scopedDirectCall(directCallsApi.read(context.scope.origin, context.token, id), context)
    }
    override suspend fun directCallAction(id: String, action: DirectCallAction, clientId: String): DirectCall = meetingOperation(false) { context ->
        if (action == DirectCallAction.ACCEPT) checkDirectMediaSupport()
        scopedDirectCall(directCallsApi.action(context.scope.origin, context.token, id, action, clientId), context)
    }
    private fun checkDirectMediaSupport() {
        if (state.value.session?.capabilities?.directCallMediaE2ee == true) directMediaUnavailable()
    }
    private fun directMediaUnavailable(): Nothing = throw AppFailure(FailureKind.INCOMPATIBLE_SERVER,
        "Для личных звонков со сквозным шифрованием откройте веб-версию MeetSpace.")

    private fun scopedDirectCall(call: DirectCall, context: AuthContext): DirectCall = call.also {
        if (context.scope.accountId !in setOf(it.callerUserId, it.calleeUserId)) throw InvalidContract()
    }

    override suspend fun openCall(conferenceId: String): CallSignaling = openScopedCall(conferenceId, null)
    override suspend fun openDirectCall(conferenceId: String, clientId: String): CallSignaling = openScopedCall(conferenceId, inputId(clientId))
    private suspend fun openScopedCall(conferenceId: String, clientId: String?): CallSignaling = sessionOperation(readOnly = true) { context ->
        if (runCatching { UUID.fromString(conferenceId).toString() }.getOrNull() != conferenceId) throw InvalidContract()
        if (clientId != null) {
            checkDirectMediaSupport()
            // Earlier releases support E2EE rooms without advertising the capability.
            // Only legacy servers without the policy route use ordinary direct media.
            try {
                messagingApi.request(context.scope.origin, context.token, listOf("conferences", conferenceId, "e2ee"))
                directMediaUnavailable()
            } catch (failure: HttpFailure) {
                if (failure.statusCode != 404) throw failure
            }
        }
        val configuration = api.authenticatedRequest(context.scope.origin, listOf("webrtc", "config"), context.token)
        val response = messagingApi.request(context.scope.origin, context.token,
            listOf("conferences", conferenceId, "ws-ticket"), "POST", clientId?.let { fields("clientId" to it) })
        val ticket = response.text("ticket", 4096)
        if (ticket.isBlank() || ticket.any { it.isWhitespace() || it.isISOControl() }) throw InvalidContract()
        call.getAndSet(null)?.close()
        ScopedCallSignaling(configuration, api, context.scope.origin, conferenceId, ticket) { connection, sequence, mic, camera, screen ->
            meetingOperation(readOnly = false) { current ->
                if (current !== context) throw AppFailure(FailureKind.SESSION_EXPIRED, "Учётная запись изменилась.")
                if (runCatching { UUID.fromString(connection).toString() }.getOrNull() != connection) throw InvalidContract()
                api.authenticatedRequest(current.scope.origin, listOf("conferences", conferenceId, "participants", "me", "media"),
                    current.token, method = "PUT", payload = "{\"connectionId\":\"$connection\",\"sequence\":$sequence,\"microphoneEnabled\":$mic,\"cameraEnabled\":$camera,\"screenSharing\":$screen}")
                Unit
            }
        }.also { session ->
            call.set(session)
            session.messages.invokeOnClose { call.compareAndSet(session, null) }
        }
    }

    override suspend fun timeline(query: MeetingsQuery): MeetingPage = meetingOperation(readOnly = true) {
        meetingsApi.timeline(it.scope.origin, it.token, query)
    }

    override suspend fun conference(id: String): Meeting = meetingOperation(readOnly = true) {
        meetingsApi.conference(it.scope.origin, it.token, id)
    }

    override suspend fun createMeeting(input: MeetingInput): Meeting = meetingOperation(readOnly = false) {
        meetingsApi.create(it.scope.origin, it.token, input)
    }

    override suspend fun scheduleMeeting(id: String, scheduledAt: Instant, plannedDurationMin: Int?): Meeting =
        meetingOperation(readOnly = false) { meetingsApi.schedule(it.scope.origin, it.token, id, scheduledAt, plannedDurationMin) }

    override suspend fun transitionMeeting(id: String, transition: MeetingTransition): Meeting =
        meetingOperation(readOnly = false) { meetingsApi.transition(it.scope.origin, it.token, id, transition) }

    override suspend fun participants(id: String) = meetingOperation(true) { meetingsApi.participants(it.scope.origin, it.token, id) }
    override suspend fun admitParticipant(id: String, participantId: String, admit: Boolean) = meetingOperation(false) {
        meetingsApi.control(it.scope.origin, it.token, id, participantId, null, admit)
    }
    override suspend fun moderateParticipant(id: String, participantId: String, action: MeetingModeration) = meetingOperation(false) {
        meetingsApi.control(it.scope.origin, it.token, id, participantId, action, null)
    }
    override suspend fun invitationUsers(id: String, query: String) = meetingOperation(true) {
        val response = messagingApi.request(it.scope.origin, it.token, listOf("conferences", inputId(id), "invitation-users"), query = mapOf("query" to inputText(query, 100, true)))
        response.items(20).map { user -> MeetingInviteUser(user.id(), user.text("displayName", 400), user.text("email", 254)) }
    }
    override suspend fun inviteParticipants(id: String, userIds: List<String>, emails: List<String>) { meetingOperation(false) {
        if (userIds.size + emails.size !in 1..20 || userIds.distinct().size != userIds.size || emails.any { email -> email.length > 254 || !email.matches(Regex("[^\\s@]+@[^\\s@]+\\.[^\\s@]+")) }) input()
        messagingApi.request(it.scope.origin, it.token, listOf("conferences", inputId(id), "invitations"), "POST", fields("userIds" to userIds.map(::inputId), "emails" to emails))
    } }
    override suspend fun membership(id: String): MeetingParticipant? = meetingOperation(readOnly = true) {
        meetingsApi.membership(it.scope.origin, it.token, id)?.also { member ->
            if (member.userId != it.scope.accountId) throw InvalidContract()
        }
    }

    override suspend fun joinMeeting(id: String, inviteCode: String?): MeetingParticipant = meetingOperation(readOnly = false) {
        meetingsApi.join(it.scope.origin, it.token, id, inviteCode).also { member ->
            if (member.userId != it.scope.accountId) throw InvalidContract()
        }
    }

    override suspend fun joinInvite(rawCodeOrUrl: String): MeetingParticipant = meetingOperation(readOnly = false) {
        meetingsApi.joinInvite(it.scope.origin, it.token, rawCodeOrUrl).also { member ->
            if (member.userId != it.scope.accountId) throw InvalidContract()
        }
    }

    override suspend fun leaveMeeting(id: String): MeetingParticipant = meetingOperation(readOnly = false) {
        meetingsApi.leave(it.scope.origin, it.token, id).also { member ->
            if (member.userId != it.scope.accountId) throw InvalidContract()
        }
    }

    override suspend fun history(id: String): MeetingHistory = meetingOperation(readOnly = true) {
        meetingsApi.history(it.scope.origin, it.token, id)
    }

    override suspend fun updateDisplayName(displayName: String): User = updateAccountProfile(displayName, null)

    override suspend fun updateAccountProfile(displayName: String?, bio: String?): User = meetingOperation(readOnly = false) { context ->
        val name = displayName?.trim()?.also {
            if (it.isEmpty() || it.codePointCount(0, it.length) > 100 || it.any(Char::isISOControl)) {
                throw AppFailure(FailureKind.VALIDATION, "Имя должно содержать от 1 до 100 символов без управляющих знаков.")
            }
        }
        val about = bio?.let(ProfileBioValidation::normalize)?.also {
            if (!ProfileBioValidation.isValid(it)) {
                throw AppFailure(FailureKind.VALIDATION, "Поле «О себе» должно содержать до ${ProfileBioValidation.MAX_CHARACTERS} символов.")
            }
            if (state.value.session?.user?.bio == null) {
                throw AppFailure(FailureKind.INCOMPATIBLE_SERVER, "Поле «О себе» недоступно на этом сервере.")
            }
        }
        if (name == null && about == null) throw AppFailure(FailureKind.VALIDATION, "Внесите изменения в профиль.")
        val user = api.updateAccountProfile(context.scope.origin, context.token, context.jar, name, about)
        if (about != null && user.bio != about) throw InvalidContract()
        applyProfileUser(context, user, storeCredentials = true)
    }

    override suspend fun userAvatar(userId: String) = meetingOperation(true) {
        api.avatar(it.scope.origin, listOf("users", inputId(userId), "avatar", "content"), it.token)
    }

    override suspend fun putUserAvatar(mimeType: String, bytes: ByteArray): User = meetingOperation(false) { context ->
        applyProfileUser(context, api.putUserAvatar(context.scope.origin, context.token, mimeType, bytes))
    }

    override suspend fun deleteUserAvatar(): User = meetingOperation(false) { context ->
        applyProfileUser(context, api.deleteUserAvatar(context.scope.origin, context.token))
    }

    private suspend fun applyProfileUser(context: AuthContext, user: User, storeCredentials: Boolean = false): User {
        val previous = state.value.session ?: throw InvalidContract()
        if (user.id != context.scope.accountId || user.email != previous.user.email || user.isAdmin != previous.user.isAdmin) {
            throw InvalidContract()
        }
        if (storeCredentials) context.jar.stored()?.let { credentials.write(context.scope, it) }
        val updatedUser = if (user.bio == null) user.copy(bio = previous.user.bio) else user
        persist(state.value.copy(session = previous.copy(user = updatedUser), profiles = state.value.profiles.map {
            if (it.id == state.value.selectedProfileId) it.copy(accountName = user.displayLabel) else it
        }))
        return updatedUser
    }

    // Capture the owner before waiting. A login may replace it even on the same server/account.
    private suspend fun <T> withCurrentIdentity(block: suspend () -> T): T {
        val expected = active
        val profileId = state.value.selectedProfileId
        return mutex.withLock {
            currentCoroutineContext().ensureActive()
            if (expected !== active || profileId != state.value.selectedProfileId) {
                throw AppFailure(FailureKind.CONFLICT, "Профиль изменился. Повторите действие в нужном аккаунте.")
            }
            block()
        }
    }

    // Keep JSON mapping and attachment checksums off the caller's UI thread. Resource factories
    // use sessionOperation directly so a dispatcher hop cannot discard a newly opened channel or lease.
    private suspend fun <T> meetingOperation(readOnly: Boolean, block: suspend (AuthContext) -> T): T =
        sessionOperation(readOnly) { context -> withContext(Dispatchers.Default) { block(context) } }

    private suspend fun <T> sessionOperation(readOnly: Boolean, block: suspend (AuthContext) -> T): T = withCurrentIdentity {
        protectMeeting(readOnly) {
            val context = active ?: throw AppFailure(FailureKind.SESSION_EXPIRED, "Войдите в учётную запись MeetSpace.")
            if (state.value.selectedProfile?.origin != context.scope.origin ||
                state.value.session?.user?.id != context.scope.accountId) throw InvalidContract()
            try {
                block(context)
            } catch (failure: HttpFailure) {
                if (failure.statusCode != 401) throw failure
                refreshActive(context)
                if (!readOnly) throw AppFailure(FailureKind.CONFLICT, "Сессия обновлена. Повторите действие.")
                try {
                    block(context)
                } catch (retryFailure: HttpFailure) {
                    if (retryFailure.statusCode == 401) expire(context.scope)
                    throw retryFailure
                }
            }
        }
    }

    private suspend fun refreshActive(context: AuthContext) {
        try {
            if (context.jar.stored() == null) throw HttpFailure(401)
            val fresh = api.refresh(context.scope.origin, context.jar)
            if (fresh.user.id != context.scope.accountId) throw InvalidContract()
            val cookie = context.jar.stored() ?: throw InvalidContract()
            // The server already rotated the session. Only finish the local commit on cancellation.
            withContext(NonCancellable) {
                credentials.write(context.scope, cookie)
                context.token = fresh.token
            }
            currentCoroutineContext().ensureActive()
        } catch (failure: HttpFailure) {
            if (failure.statusCode == 401) expire(context.scope)
            throw failure
        } catch (invalid: InvalidContract) {
            expire(context.scope)
            throw invalid
        }
    }

    private suspend fun expire(scope: SessionScope) = withContext(NonCancellable) {
        clearMemory()
        val cleared = state.value.copy(profiles = state.value.profiles.map {
                if (it.origin == scope.origin && it.accountId == scope.accountId)
                it.copy(accountId = null, accountEmail = null, accountName = null) else it
        })
        mutableState.value = cleared
        var cleanupFailed = false
        try { persist(cleared) } catch (_: Exception) { cleanupFailed = true }
        try { credentials.delete(scope) } catch (_: Exception) { cleanupFailed = true }
        if (cleanupFailed) throw storageFailure()
    }

    private suspend fun <T> protectMeeting(readOnly: Boolean, block: suspend () -> T): T = try {
        protect {
            try { block() } catch (failure: HttpFailure) {
                throw when (failure.statusCode) {
                    400, 422 -> AppFailure(FailureKind.VALIDATION, "Проверьте введённые данные.")
                    404 -> AppFailure(FailureKind.NOT_FOUND, "Запрошенные данные не найдены либо больше недоступны.")
                    409 -> AppFailure(FailureKind.CONFLICT, "Состояние изменилось. Обновите данные перед повтором действия.")
                    else -> failure
                }
            }
        }
    } catch (failure: AppFailure) {
        if (!readOnly && failure.kind in setOf(FailureKind.NETWORK, FailureKind.TIMEOUT, FailureKind.UNAVAILABLE)) {
            throw AppFailure(failure.kind, "Ответ сервера не подтверждён. Обновите данные перед повторным действием.")
        }
        throw failure
    }

    override suspend fun addServer(rawUrl: String): ServerProfile = mutex.withLock {
        protect {
            loadSettings()
            val origin = ServerOrigin.normalize(rawUrl)
            // This public request has neither cookies nor Authorization, even for an existing profile.
            val version = api.version(origin)
            val previous = state.value
            val profile = previous.profiles.firstOrNull { it.origin == origin }
                ?: ServerProfile(UUID.randomUUID().toString(), origin)
            clearMemory()
            persist(previous.copy(
                profiles = if (profile in previous.profiles) previous.profiles else previous.profiles + profile,
                selectedProfileId = profile.id, version = version, session = null,
            ))
            if (profile.accountId != null) restoreCurrent(probe = false)
            profile
        }
    }

    /** Authenticate a separate jar first. Failed additions leave the current identity untouched. */
    override suspend fun addAccount(rawUrl: String, email: String, password: String, displayName: String?): RegistrationResult = mutex.withLock {
        protect {
            loadSettings()
            val origin = ServerOrigin.normalize(rawUrl)
            val address = email.trim().lowercase(Locale.ROOT)
            if (address.isEmpty() || address.length > 254 || '@' !in address ||
                address.any { it.isWhitespace() || it.isISOControl() } || password.isEmpty() || password.length > 1024) {
                throw AppFailure(FailureKind.VALIDATION, "Введите email и пароль учётной записи.")
            }
            displayName?.let { RegistrationValidation.error(it, address, password)?.let { error ->
                throw AppFailure(FailureKind.VALIDATION, error.message)
            } }
            val sameOrigin = state.value.profiles.filter { it.origin == origin && it.accountId != null }
            if (sameOrigin.size >= MAX_ACCOUNTS_PER_SERVER && sameOrigin.none { it.accountEmail.equals(address, true) }) {
                throw AppFailure(FailureKind.CONFLICT, "На этом сервере уже сохранено максимальное число аккаунтов.")
            }
            val version = api.version(origin)
            val created = displayName?.let { protect(isRegistration = true) {
                api.register(origin, it.trim(), address, password).also { result ->
                    if (result.user.email != address) throw InvalidContract()
                }
            } }
            val profile = ServerProfile(UUID.randomUUID().toString(), origin)
            if (created != null) {
                completeRegistration(profile, address, password, created, version)
            } else {
                val user = protect(isLogin = true) { signIn(profile, address, password, version = version) }
                RegistrationResult(user, signedIn = true)
            }
        }
    }

    override suspend fun selectServer(profileId: String) = mutex.withLock {
        protect {
            loadSettings()
            if (state.value.profiles.none { it.id == profileId }) throw AppFailure(
                FailureKind.INVALID_URL, "Выбранный профиль сервера больше не существует.")
            clearMemory()
            persist(state.value.copy(selectedProfileId = profileId, version = null, session = null))
            restoreCurrent(probe = true)
        }
    }

    override suspend fun removeServer(profileId: String) = mutex.withLock {
        protect {
            loadSettings()
            val profile = state.value.profiles.firstOrNull { it.id == profileId } ?: return@protect
            val selected = profile.id == state.value.selectedProfileId
            if (selected) clearMemory()
            profile.scope()?.let { credentials.delete(it) }
            persist(state.value.copy(
                profiles = state.value.profiles.filterNot { it.id == profileId },
                selectedProfileId = state.value.selectedProfileId.takeUnless { selected },
                version = state.value.version.takeUnless { selected },
                session = state.value.session.takeUnless { selected },
            ))
        }
    }

    /** Permanently deletes the signed-in account on the server, then removes its local session. */
    override suspend fun deleteAccount(password: String) = withCurrentIdentity {
        protect {
            loadSettings()
            if (password.isEmpty() || password.length > 1024) throw AppFailure(
                FailureKind.VALIDATION, "Введите пароль текущего аккаунта.")
            val profile = selected()
            val context = active?.takeIf { it.scope.origin == profile.origin && it.scope.accountId == profile.accountId }
                ?: throw AppFailure(FailureKind.SESSION_EXPIRED, "Войдите в аккаунт ещё раз перед удалением.")
            try {
                api.deleteAccount(profile.origin, context.token, context.jar, password)
            } catch (failure: HttpFailure) {
                if (failure.statusCode == 401) {
                    refreshActive(context)
                    // Never retry a destructive request automatically.
                    throw AppFailure(FailureKind.CONFLICT, "Сессия обновлена. Подтвердите удаление ещё раз.")
                }
                throw when (failure.statusCode) {
                    422 -> AppFailure(FailureKind.INVALID_CREDENTIALS, "Неверный пароль. Аккаунт не удалён.")
                    409 -> AppFailure(FailureKind.CONFLICT, "Сначала завершите активные встречи и звонки и передайте владение группами.")
                    else -> failure
                }
            }

            val scope = profile.scope()
            var cleanupFailed = false
            withContext(NonCancellable) {
                if (scope != null && secureEngine != null) {
                    try {
                        secureEngine.call(scope.origin, scope.accountId, "eraseAccount", buildJsonObject {}) { throw InvalidContract() }
                    } catch (_: Exception) { cleanupFailed = true }
                }
                clearMemory()
                try { scope?.let { credentials.delete(it) } } catch (_: Exception) { cleanupFailed = true }
                val remaining = state.value.profiles.filterNot { it.id == profile.id }
                val nextId = remaining.firstOrNull { it.accountId != null }?.id ?: remaining.firstOrNull()?.id
                val cleared = state.value.copy(profiles = remaining, selectedProfileId = nextId, version = null, session = null)
                mutableState.value = cleared
                try { persist(cleared) } catch (_: Exception) { cleanupFailed = true }
            }
            // Deletion is already confirmed. A failure while restoring another account must not
            // make the UI claim that the deleted account still exists.
            try { if (state.value.selectedProfileId != null) restoreCurrent(probe = true) }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { mutableState.value = state.value.copy(version = null, session = null) }
            if (cleanupFailed) throw AppFailure(FailureKind.STORAGE,
                "Аккаунт удалён на сервере, но локальную сессию не удалось очистить. Очистите данные приложения.")
        }
    }

    override suspend fun joinGuest(invitation: String, displayName: String): Unit = withCurrentIdentity {
        protect {
            loadSettings()
            if (state.value.session != null) throw AppFailure(FailureKind.CONFLICT, "Для входа гостем выйдите из аккаунта.")
            val profile = selected()
            if (profile.accountId != null) throw AppFailure(FailureKind.CONFLICT, "Сначала выйдите из сохранённого аккаунта.")
            val name = displayName.trim()
            if (name.isBlank() || name.codePointCount(0, name.length) > 80 || name.any(Char::isISOControl)) throw AppFailure(FailureKind.VALIDATION, "Введите имя от 1 до 80 символов.")
            val code = MeetingInvites.parse(profile.origin, invitation)
            if (state.value.version == null) mutableState.value = state.value.copy(version = api.version(profile.origin))
            val guest = api.joinGuest(profile.origin, code, name)
            val meeting = meetingsApi.conference(profile.origin, guest.token, guest.conferenceId)
            val member = meetingsApi.membership(profile.origin, guest.token, guest.conferenceId) ?: throw InvalidContract()
            // Current API represents guests as scoped users with participant membership;
            // older servers used the guest role. Neither may gain owner/co-host privileges.
            if (member.userId != guest.user.id || member.role !in setOf("guest", "participant") || meeting.isClosed) throw InvalidContract()
            clearMemory()
            active = AuthContext(SessionScope(profile.origin, guest.user.id), guest.token, SessionCookieJar(profile.origin))
            // Guest credentials and identity are deliberately never written to either store.
            mutableState.value = state.value.copy(session = AccountSession(guest.user, Capabilities(), false, meeting))
        }
    }
    override suspend fun refreshGuestMeeting() {
        val id = state.value.session?.guestMeeting?.id ?: return
        meetingOperation(true) { context ->
            val meeting = meetingsApi.conference(context.scope.origin, context.token, id)
            val session = state.value.session ?: throw InvalidContract()
            if (session.guestMeeting?.id != id) throw InvalidContract()
            mutableState.value = state.value.copy(session = session.copy(guestMeeting = meeting))
        }
    }

    override suspend fun login(email: String, password: String) = withCurrentIdentity {
        protect(isLogin = true) {
            loadSettings()
            val profile = selected()
            val address = email.trim().lowercase(Locale.ROOT)
            if (address.isEmpty() || address.length > 254 || '@' !in address ||
                address.any { it.isWhitespace() || it.isISOControl() } || password.isEmpty() || password.length > 1024) {
                throw AppFailure(FailureKind.INVALID_CREDENTIALS, "Введите email и пароль учётной записи.")
            }
            if (state.value.version == null) {
                // A failed restart/switch probe must not make credentials the first request.
                mutableState.value = state.value.copy(version = api.version(profile.origin))
            }
            signIn(profile, address, password)
            Unit
        }
    }

    override suspend fun register(displayName: String, email: String, password: String): RegistrationResult = withCurrentIdentity {
        protect {
            loadSettings()
            val profile = selected()
            if (state.value.session != null) throw AppFailure(FailureKind.CONFLICT, "Сначала выйдите из текущего аккаунта.")
            RegistrationValidation.error(displayName, email, password)?.let {
                throw AppFailure(FailureKind.VALIDATION, it.message)
            }
            val address = email.trim().lowercase(Locale.ROOT)
            RegistrationValidation.error(displayName, address, password)?.let {
                throw AppFailure(FailureKind.VALIDATION, it.message)
            }
            if (state.value.version == null) mutableState.value = state.value.copy(version = api.version(profile.origin))
            val created = protect(isRegistration = true) {
                api.register(profile.origin, displayName.trim(), address, password).also {
                    if (it.user.email != address) throw InvalidContract()
                }
            }
            completeRegistration(profile, address, password, created)
        }
    }

    private suspend fun completeRegistration(profile: ServerProfile, address: String, password: String,
        created: CreatedAccount, version: ServerVersion? = null): RegistrationResult {
        if (created.emailVerificationRequired) {
            return RegistrationResult(created.user, signedIn = false, emailVerificationRequired = true)
        }
        return try {
            val user = protect(isLogin = true) {
                signIn(profile, address, password, expectedUserId = created.user.id, version = version)
            }
            RegistrationResult(user, signedIn = true)
        } catch (failure: AppFailure) {
            // Account creation already succeeded. The user can retry sign-in separately.
            RegistrationResult(created.user, signedIn = false, signInFailure = failure.message)
        }
    }

    private suspend fun signIn(profile: ServerProfile, address: String, password: String, expectedUserId: String? = null,
        version: ServerVersion? = null): User {
        val jar = SessionCookieJar(profile.origin)
        try {
            val signedIn = api.login(profile.origin, address, password, jar)
            if (expectedUserId != null && signedIn.user.id != expectedUserId) throw InvalidContract()
            return commitLogin(profile, signedIn, jar, version)
        } finally {
            if (active?.jar !== jar) jar.clear()
        }
    }

    private suspend fun commitLogin(profile: ServerProfile, signedIn: LoginCredentials, jar: SessionCookieJar,
        version: ServerVersion?): User {
        val candidate = AuthContext(SessionScope(profile.origin, signedIn.user.id), signedIn.token, jar)
        val user = authenticatedGet(candidate) { api.me(profile.origin, candidate.token, jar) }
        if (user.id != candidate.scope.accountId) throw InvalidContract()
        val capabilities = authenticatedGet(candidate) { api.capabilities(profile.origin, candidate.token, jar) }
        val stored = jar.stored()
        val updatedProfile = profile.copy(accountId = user.id, accountEmail = user.email, accountName = user.displayLabel)
        val otherProfiles = state.value.profiles.filterNot {
            it.id == profile.id || it.origin == profile.origin && (it.accountId == user.id || it.accountId == null)
        }
        // Commit the credential and profile together; cancellation cannot leave half an identity.
        withContext(NonCancellable) {
            val previousCredential = credentials.read(candidate.scope)
            try {
                if (stored != null) credentials.write(candidate.scope, stored) else credentials.delete(candidate.scope)
                persist(state.value.copy(
                    profiles = otherProfiles + updatedProfile, selectedProfileId = profile.id, version = version ?: state.value.version,
                    session = AccountSession(user, capabilities, stored != null),
                ), activate = candidate)
            } catch (failure: Exception) {
                try {
                    if (previousCredential != null) credentials.write(candidate.scope, previousCredential) else credentials.delete(candidate.scope)
                } catch (_: Exception) { throw storageFailure() }
                throw failure
            }
            profile.scope()?.takeIf { it != candidate.scope }?.let { credentials.delete(it) }
        }
        return user
    }

    override suspend fun deviceAction(action: DeviceAction, origin: String, userId: String,
        qr: String, fingerprint: String, code: String): DeviceLinkState {
        if (ServerOrigin.normalize(origin) != origin) throw InvalidContract()
        val args = buildJsonObject {
            if (qr.isNotEmpty()) put("qr", qr)
            if (fingerprint.isNotEmpty()) put("fingerprint", fingerprint)
            if (code.isNotEmpty()) put("code", code)
        }
        val engine = secureEngine ?: secureFailure()
        if (userId.isNotEmpty()) return meetingOperation(false) { context ->
            if (context.scope != SessionScope(origin, userId) || state.value.session?.guestMeeting != null ||
                action in setOf(DeviceAction.BEGIN, DeviceAction.PREVIEW, DeviceAction.FINISH)) throw InvalidContract()
            if (action == DeviceAction.REQUEST) {
                val trusted = if (qr.startsWith("$origin/login#ms-invite=")) null else origin
                if (PairingLink.origin(qr, trusted) != origin) throw InvalidContract()
            }
            val result = engine.call(origin, userId, action.wire, args, SecureTransport(api, origin, userId, context.token)::exchange)
            DeviceLinkState(result)
        }
        return withCurrentIdentity {
            protect(isLogin = true) {
                loadSettings()
                if (active != null || state.value.session != null ||
                    action !in setOf(DeviceAction.BEGIN, DeviceAction.PREVIEW, DeviceAction.FINISH, DeviceAction.CANCEL)) {
                    throw AppFailure(FailureKind.CONFLICT, "Аккаунт изменился. Откройте QR-код заново.")
                }
                if (action == DeviceAction.BEGIN) {
                    if (qr.isNotEmpty() && PairingLink.origin(qr) != origin) throw InvalidContract()
                    api.version(origin)
                }
                val finish = action == DeviceAction.FINISH
                val version = if (finish) api.version(origin) else null
                val jar = if (finish) SessionCookieJar(origin) else null
                val transport = SecureTransport(api, origin, "", loginJar = jar)
                try {
                    val result = engine.call(origin, "", action.wire, args, transport::exchange)
                    if (!finish) return@protect DeviceLinkState(result)
                    val account = transport.login ?: throw InvalidContract()
                    if (jar == null || jar.stored() == null) throw InvalidContract()
                    val candidates = state.value.profiles.filter { it.origin == origin && it.accountId != null }
                    if (candidates.size >= MAX_ACCOUNTS_PER_SERVER && candidates.none { it.accountId == account.user.id }) {
                        throw AppFailure(FailureKind.CONFLICT, "На этом сервере уже сохранено максимальное число аккаунтов.")
                    }
                    val profile = state.value.profiles.firstOrNull { it.origin == origin && it.accountId == account.user.id }
                        ?: ServerProfile(UUID.randomUUID().toString(), origin)
                    commitLogin(profile, account, jar, version)
                    DeviceLinkState(buildJsonObject {})
                } finally {
                    if (jar != null && active?.jar !== jar) jar.clear()
                }
            }
        }
    }


    override suspend fun restore() = mutex.withLock {
        protect {
            clearMemory()
            initialized = false
            loadSettings()
            restoreCurrent(probe = true)
        }
    }

    override suspend fun logout(): LogoutResult = withCurrentIdentity {
        protect {
            loadSettings()
            val profile = state.value.selectedProfile ?: return@protect LogoutResult(remoteConfirmed = false)
            val scope = profile.scope()
            val context = active
            var confirmed = false
            try {
                val stored = if (context == null && scope != null) credentials.read(scope) else null
                if (context != null || stored != null) {
                    val jar = context?.jar ?: SessionCookieJar(profile.origin, stored)
                    try {
                        api.logout(profile.origin, context?.token, jar)
                    } finally {
                        jar.clear()
                    }
                    confirmed = true
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // The result distinguishes remote revocation from a local/offline logout.
            } finally {
                withContext(NonCancellable) {
                    clearMemory()
                    val cleared = state.value.copy(profiles = state.value.profiles.map {
                        if (it.id == profile.id) it.copy(accountId = null, accountEmail = null, accountName = null) else it
                    })
                    mutableState.value = cleared
                    // Try both durable protections. A failed file deletion must not leave a profile
                    // pointing at that credential; a failed preference write must still erase it.
                    var cleanupFailed = false
                    try { persist(cleared) } catch (_: Exception) { cleanupFailed = true }
                    try { scope?.let { credentials.delete(it) } } catch (_: Exception) { cleanupFailed = true }
                    if (cleanupFailed) throw storageFailure()
                }
            }
            LogoutResult(confirmed)
        }
    }

    override suspend fun setTheme(mode: ThemeMode) = mutex.withLock {
        protect {
            loadSettings()
            persist(state.value.copy(theme = mode))
        }
    }

    private suspend fun restoreCurrent(probe: Boolean) {
        val profile = state.value.selectedProfile ?: return
        if (probe) mutableState.value = state.value.copy(version = api.version(profile.origin))
        val scope = profile.scope() ?: return
        val stored = credentials.read(scope) ?: return
        val jar = SessionCookieJar(profile.origin, stored)
        try {
            val signedIn = api.refresh(profile.origin, jar)
            if (signedIn.user.id != scope.accountId) throw InvalidContract()
            // Preserve a rotated cookie even if a later discovery GET fails.
            val rotated = jar.stored() ?: throw InvalidContract()
            withContext(NonCancellable) { credentials.write(scope, rotated) }
            currentCoroutineContext().ensureActive()
            val candidate = AuthContext(scope, signedIn.token, jar, refreshed = true)
            val user = authenticatedGet(candidate) { api.me(profile.origin, candidate.token, jar) }
            if (user.id != scope.accountId) throw InvalidContract()
            val capabilities = authenticatedGet(candidate) { api.capabilities(profile.origin, candidate.token, jar) }
            val fresh = jar.stored() ?: throw InvalidContract()
            if (fresh != rotated) credentials.write(scope, fresh)
            persist(state.value.copy(
                profiles = state.value.profiles.map { if (it.id == profile.id) it.copy(accountEmail = user.email, accountName = user.displayLabel) else it },
                session = AccountSession(user, capabilities, supportsPersistentSession = true),
            ), activate = candidate)
        } catch (error: HttpFailure) {
            if (error.statusCode == 401) expire(scope)
            throw error
        } catch (error: InvalidContract) {
            // A refresh returning another account must not be reused on subsequent starts.
            expire(scope)
            throw error
        } finally {
            if (active?.jar !== jar) jar.clear()
        }
    }

    /** Only safe GET requests retry; 403 is final and an operation refreshes at most once. */
    private suspend fun <T> authenticatedGet(context: AuthContext, request: suspend () -> T): T = try {
        request()
    } catch (error: HttpFailure) {
        if (error.statusCode != 401 || context.refreshed || context.jar.stored() == null) throw error
        context.refreshed = true
        val fresh = api.refresh(context.scope.origin, context.jar)
        if (fresh.user.id != context.scope.accountId) throw InvalidContract()
        context.token = fresh.token
        request()
    }

    private suspend fun loadSettings() {
        if (initialized) return
        val saved = preferences.read()
        // Treat a corrupt/hand-edited profile file as unavailable, never as a credential routing source.
        if (saved.profiles.map { it.id }.distinct().size != saved.profiles.size ||
            saved.profiles.filter { it.accountId != null }.let { accounts -> accounts.map { it.origin to it.accountId }.distinct().size != accounts.size } ||
            saved.profiles.any { it.id.isBlank() || ServerOrigin.normalize(it.origin) != it.origin ||
                it.accountId?.let { id -> id.isBlank() || id.length > 128 || id.any(Char::isISOControl) } == true ||
                it.accountEmail?.let { email -> email.length > 254 || email.any(Char::isISOControl) } == true ||
                it.accountName?.let { name -> name.length > 256 || name.any(Char::isISOControl) } == true }) throw storageFailure()
        mutableState.value = RepositoryState(saved.profiles,
            saved.selectedProfileId?.takeIf { id -> saved.profiles.any { it.id == id } }, theme = saved.theme)
        initialized = true
    }

    private suspend fun persist(next: RepositoryState, activate: AuthContext? = null) {
        preferences.write(PersistedSettings(next.profiles, next.selectedProfileId, next.theme))
        // A StateFlow collector may immediately submit work for the newly published session.
        if (activate != null) {
            clearMemory(clearSessionState = false)
            active = activate
        }
        mutableState.value = next
    }

    private fun selected(): ServerProfile = state.value.selectedProfile ?: throw AppFailure(
        FailureKind.INVALID_URL, "Сначала подключитесь к серверу MeetSpace.")

    private fun ServerProfile.scope(): SessionScope? = accountId?.let { SessionScope(origin, it) }

    private fun clearMemory(clearSessionState: Boolean = true) {
        val leases = synchronized(recordingLeases) { recordingLeases.toList().also { recordingLeases.clear() } }
        leases.forEach { it.close() }
        call.getAndSet(null)?.close()
        userEvents.getAndSet(null)?.close()
        secureEngine?.reset()
        active?.token = ""
        active?.jar?.clear()
        active = null
        if (clearSessionState) mutableState.value = state.value.copy(session = null)
    }

    private suspend fun <T> protect(isLogin: Boolean = false, isRegistration: Boolean = false, block: suspend () -> T): T = try {
        block()
    } catch (cancelled: CancellationException) { throw cancelled }
    catch (safe: AppFailure) { throw safe }
    catch (error: HttpFailure) {
        throw when (error.statusCode) {
            409 -> AppFailure(FailureKind.CONFLICT, if (isRegistration) "Аккаунт с таким email уже существует. Войдите или используйте другой адрес." else "Состояние изменилось. Попробуйте ещё раз.")
            401, 403 -> if (isRegistration) AppFailure(FailureKind.FORBIDDEN, "Сервер не разрешил регистрацию. Обратитесь к администратору.")
                else if (error.statusCode == 403) AppFailure(FailureKind.FORBIDDEN, "Сервер запретил доступ к этому действию.")
                else if (isLogin) AppFailure(FailureKind.INVALID_CREDENTIALS, "Неверный email или пароль, либо сессия истекла.")
                else AppFailure(FailureKind.SESSION_EXPIRED, "Сессия истекла. Войдите снова.")
            429 -> AppFailure(FailureKind.RATE_LIMITED, "Слишком много запросов. Попробуйте позже.")
            404, 405, 410 -> AppFailure(FailureKind.INCOMPATIBLE_SERVER, "Сервер не поддерживает необходимый API MeetSpace.")
            400, 422 -> AppFailure(if (isRegistration) FailureKind.VALIDATION else FailureKind.INVALID_CREDENTIALS, "Проверьте введённые данные.")
            else -> AppFailure(FailureKind.UNAVAILABLE, "Сервер временно недоступен. Попробуйте позже.")
        }
    } catch (_: SSLException) {
        throw AppFailure(FailureKind.TLS, "Не удалось подтвердить защищённое соединение. Проверьте сертификат сервера.")
    } catch (_: InterruptedIOException) {
        throw AppFailure(FailureKind.TIMEOUT, if (isRegistration) "Подтверждение регистрации не получено. Аккаунт мог быть создан — попробуйте войти." else "Сервер не ответил вовремя. Попробуйте ещё раз.")
    } catch (_: IOException) {
        throw AppFailure(FailureKind.NETWORK, if (isRegistration) "Подтверждение регистрации не получено. Проверьте соединение и попробуйте войти." else "Не удалось связаться с сервером. Проверьте адрес и соединение.")
    } catch (_: InvalidContract) {
        throw AppFailure(FailureKind.INVALID_RESPONSE, if (isRegistration) "Ответ регистрации не подтверждён. Попробуйте войти с указанными данными." else "Ответ сервера не соответствует API MeetSpace.")
    } catch (_: Exception) {
        throw AppFailure(FailureKind.UNAVAILABLE, "Не удалось выполнить действие. Попробуйте ещё раз.")
    }

    private class AuthContext(
        val scope: SessionScope,
        var token: String,
        val jar: SessionCookieJar,
        var refreshed: Boolean = false,
    )

    private companion object { const val MAX_ACCOUNTS_PER_SERVER = 5 }
}
