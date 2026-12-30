package com.meetspace.core.data

import com.meetspace.core.model.*
import java.security.MessageDigest
import java.time.Instant
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.*
import okhttp3.OkHttpClient
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test

class MessagingRepositoryTest {
    private lateinit var server: MockWebServer
    private lateinit var repository: DefaultFoundationRepository
    private lateinit var origin: String
    private lateinit var client: OkHttpClient
    private lateinit var certificates: HandshakeCertificates

    @Before fun setup() {
        val cert = HeldCertificate.Builder().addSubjectAlternativeName("localhost").build()
        certificates = HandshakeCertificates.Builder().heldCertificate(cert).build()
        val trust = HandshakeCertificates.Builder().addTrustedCertificate(cert.certificate).build()
        server = tlsServer()
        origin = server.url("/").toString().removeSuffix("/")
        client = OkHttpClient.Builder().sslSocketFactory(trust.sslSocketFactory(), trust.trustManager)
            .callTimeout(5, TimeUnit.SECONDS).build()
        repository = DefaultFoundationRepository(MessagingProfiles(), MessagingCredentials(), MeetSpaceApi(client))
    }
    @After fun stop() { server.shutdown() }

    @Test fun `search context and shared pins remain scoped and encode query`() = runBlocking {
        login()
        server.enqueue(json("""{"items":[${message().dropLast(1)},"pinned":true}],"nextCursor":"next+/="}"""))
        val page = repository.searchMessages(CHAT, "text & query", "old+/=")
        assertTrue(page.items.single().pinned)
        val search = take(); assertEquals("/api/v1/conversations/$CHAT/messages/search", search.requestUrl!!.encodedPath)
        assertEquals("text & query", search.requestUrl!!.queryParameter("q")); assertEquals("old+/=", search.requestUrl!!.queryParameter("before"))
        server.enqueue(json("""{"items":[${message()}]}""")); repository.messageContext(CHAT, MESSAGE)
        assertEquals("/api/v1/conversations/$CHAT/messages/$MESSAGE/context", take().path)
        server.enqueue(json("""{"items":[${message()}]}""")); repository.messagePins(CHAT)
        assertEquals("/api/v1/conversations/$CHAT/pins", take().requestUrl!!.encodedPath)
        repeat(2) { i -> server.enqueue(json("{}")); repository.pinMessage(CHAT, MESSAGE, i == 0)
            val req = take(); assertEquals(if (i == 0) "PUT" else "DELETE", req.method); assertEquals("/api/v1/conversations/$CHAT/pins/$MESSAGE", req.path) }
    }
    @Test fun `foreign search and pinned message responses are rejected`() = runBlocking {
        login(); repeat(2) { server.enqueue(json("""{"items":[${message().replace(CHAT, OTHER)}]}""")) }
        assertFailure(FailureKind.INVALID_RESPONSE) { repository.searchMessages(CHAT, "query") }
        assertFailure(FailureKind.INVALID_RESPONSE) { repository.messagePins(CHAT) }
    }
    @Test fun `conversation contact card and materials keep the requested identifiers and cursor`() = runBlocking {
        login()
        val profile = """{"id":"$OTHER","displayName":"Анна","email":"anna@example.test","bio":"Дизайнер","createdAt":"$AT"}"""
        server.enqueue(json(item(profile)))
        assertEquals(ChatContactProfile(OTHER, "Анна", "anna@example.test", "Дизайнер"), repository.contactProfile(CHAT, OTHER))
        val contact = take()
        assertEquals("/api/v1/conversations/$CHAT/profiles/$OTHER", contact.path)
        assertEquals("Bearer access", contact.getHeader("Authorization"))

        val file = attachment("attached").dropLast(1) + """, "messageId":"$MESSAGE"}"""
        val withFile = message().replace("\"attachments\":null", "\"attachments\":[$file]")
        val materials = """{"status":"success","items":[{"message":$withFile,"attachment":$file}],"nextCursor":"next+/="}"""
        server.enqueue(json(materials))
        val page = requireNotNull(repository.conversationMaterials(CHAT, ChatMaterialKind.FILE, "old+/="))
        assertEquals(FILE, page.items.single().attachment?.id)
        assertEquals(MESSAGE, page.items.single().messageId)
        assertEquals("next+/=", page.nextCursor)
        val fileRequest = take().requestUrl!!
        assertEquals("/api/v1/conversations/$CHAT/materials", fileRequest.encodedPath)
        assertEquals("file", fileRequest.queryParameter("kind"))
        assertEquals("old+/=", fileRequest.queryParameter("before"))

        server.enqueue(json(materials.replace(CHAT, OTHER)))
        assertFailure(FailureKind.INVALID_RESPONSE) { repository.conversationMaterials(CHAT, ChatMaterialKind.FILE) }
        server.enqueue(MockResponse().setResponseCode(404))
        assertNull(repository.conversationMaterials(CHAT, ChatMaterialKind.LINK))
        server.enqueue(MockResponse().setResponseCode(404))
        assertNull(repository.contactProfile(CHAT, OTHER))
    }
    @Test fun `clear and hide use personal endpoints and not group deletion`() = runBlocking {
        login(); server.enqueue(json("{}")); repository.clearConversation(CHAT, false)
        val clear = take(); assertEquals("POST", clear.method); assertEquals("/api/v1/conversations/$CHAT/clear-history", clear.path)
        server.enqueue(json("{}")); repository.clearConversation(CHAT, true)
        val hide = take(); assertEquals("POST", hide.method); assertEquals("/api/v1/conversations/$CHAT/hide", hide.path)
    }

    @Test fun `conversation filters and cursor are encoded and bearer is scoped without cookie`() = runBlocking {
        login(); server.enqueue(json("""{"items":[${conversation()}],"nextCursor":"new+/=","unreadCount":3}"""))
        val page = repository.conversations(ChatQuery("Team & A", "group", true, "old+/="))
        assertEquals(3L, page.unreadCount); assertEquals("new+/=", page.nextCursor)
        val req = take(); assertEquals("/api/v1/conversations", req.requestUrl!!.encodedPath)
        assertEquals("old+/=", req.requestUrl!!.queryParameter("before")); assertEquals("Team & A", req.requestUrl!!.queryParameter("search"))
        assertEquals("true", req.requestUrl!!.queryParameter("unreadOnly")); assertEquals("Bearer access", req.getHeader("Authorization"))
        assertNull(req.getHeader("Cookie"))
    }
    @Test fun `stable request id is retained for repeated sends with reply and attachments`() = runBlocking {
        login(); repeat(2) { server.enqueue(json(item(message()))); repository.sendMessage(CHAT, ChatMessageInput(REQUEST, "Привет")) }
        val first = take(); val second = take()
        assertEquals(first.body.readUtf8(), second.body.readUtf8())
        assertEquals("POST", first.method); assertEquals("/api/v1/conversations/$CHAT/messages", first.path)
    }
    @Test fun `meeting and conversation sends share payload rules but keep their own routes`() = runBlocking {
        login()
        val input = ChatMessageInput(REQUEST, "  Первая\nВторая  ", OTHER, listOf(FILE))
        server.enqueue(json(item(message())))
        repository.sendMessage(CHAT, input)
        val personal = take()
        server.enqueue(json(item(message().replace("conversationId", "conferenceId"))))
        repository.sendMeetingMessage(CHAT, input)
        val meeting = take()
        assertEquals("/api/v1/conversations/$CHAT/messages", personal.path)
        assertEquals("/api/v1/conferences/$CHAT/messages", meeting.path)
        val expected = wireJson.parseToJsonElement(
            """{"clientRequestId":"$REQUEST","text":"Первая\nВторая","replyTo":"$OTHER","attachmentIds":["$FILE"]}"""
        )
        for (request in listOf(personal, meeting)) {
            assertEquals("POST", request.method)
            assertEquals(expected, wireJson.parseToJsonElement(request.body.readUtf8()))
        }
        val count = server.requestCount
        for (invalid in listOf(input.copy(replyTo = "bad"), input.copy(attachmentIds = listOf(FILE, FILE)),
            input.copy(text = " ", attachmentIds = emptyList()))) {
            assertFailure(FailureKind.VALIDATION) { repository.sendMessage(CHAT, invalid) }
            assertFailure(FailureKind.VALIDATION) { repository.sendMeetingMessage(CHAT, invalid) }
        }
        assertEquals(count, server.requestCount)
    }

    @Test fun `forwarding preserves original author and server copied attachments in destination`() = runBlocking {
        login()
        val attachment = """{"id":"$FILE","conversationId":"$CHAT","filename":"note.txt","mimeType":"text/plain","size":5,"status":"attached","messageId":"$MESSAGE"}"""
        val forwarded = message().replace("\"attachments\":null", "\"attachments\":[$attachment],\"forwardedFrom\":{\"senderName\":\"Анна\"}")
        server.enqueue(json("""{"items":[$forwarded]}""").setResponseCode(201))
        val result = repository.forwardMessages(CHAT, OTHER, listOf(MESSAGE), REQUEST).single()
        assertEquals("Анна", result.forwardedSenderName)
        assertEquals(FILE, result.attachments.single().id)
        val request = take()
        assertEquals("POST", request.method)
        assertEquals("/api/v1/conversations/$CHAT/messages/forward", request.path)
        val expected = """{"sourceType":"conversation","sourceId":"$OTHER","messageIds":["$MESSAGE"],"clientRequestId":"$REQUEST"}"""
        assertEquals(wireJson.parseToJsonElement(expected), wireJson.parseToJsonElement(request.body.readUtf8()))
        server.enqueue(json("""{"items":[${forwarded.replace(CHAT, OTHER)}]}"""))
        assertFailure(FailureKind.INVALID_RESPONSE) { repository.forwardMessages(CHAT, OTHER, listOf(MESSAGE), REQUEST) }
    }
    @Test fun `message response cannot substitute account or scope`() = runBlocking {
        login()
        server.enqueue(json(item(message().replace(CHAT, OTHER)))); assertFailure(FailureKind.INVALID_RESPONSE) { repository.sendMessage(CHAT, ChatMessageInput(REQUEST, "Привет")) }
        server.enqueue(json(item(message().replace(USER, OTHER)))); assertFailure(FailureKind.INVALID_RESPONSE) { repository.sendMessage(CHAT, ChatMessageInput(REQUEST, "Привет")) }
    }
    @Test fun `message sequence uses full 64 bit string and null attachment list is empty`() = runBlocking {
        login(); server.enqueue(json("""{"items":[${message().replace("\"sequence\":\"9\"", "\"sequence\":\"9007199254740993\"")}],"unreadCount":1,"lastReadMessageId":null}"""))
        val page = repository.messages(CHAT)
        assertEquals(9007199254740993L, page.items.single().sequence); assertTrue(page.items.single().attachments.isEmpty())
    }
    @Test fun `foreign conversation message in a history page is rejected`() = runBlocking {
        login(); server.enqueue(json("""{"items":[${message().replace(CHAT, OTHER)}],"unreadCount":1,"lastReadMessageId":null}"""))
        assertFailure(FailureKind.INVALID_RESPONSE) { repository.messages(CHAT) }
    }
    @Test fun `validation rejects path injection oversized text and duplicate attachment ids before network`() = runBlocking {
        login(); val before = server.requestCount
        assertFailure(FailureKind.VALIDATION) { repository.messages("../auth/me") }
        assertFailure(FailureKind.VALIDATION) { repository.sendMessage(CHAT, ChatMessageInput(REQUEST, "a".repeat(4001))) }
        assertFailure(FailureKind.VALIDATION) { repository.sendMessage(CHAT, ChatMessageInput(REQUEST, "", attachmentIds = listOf(FILE, FILE))) }
        assertEquals(before, server.requestCount)
    }
    @Test fun `read endpoint uses server message id and returns confirmed unread state`() = runBlocking {
        login(); server.enqueue(json("""{"item":{"lastReadMessageId":"$MESSAGE","unreadCount":0}}"""))
        assertEquals(0L, repository.markConversationRead(CHAT, MESSAGE).unreadCount)
        val request = take(); assertEquals("/api/v1/conversations/$CHAT/read", request.path)
        assertEquals("""{"messageId":"$MESSAGE"}""", request.body.readUtf8())
    }
    @Test fun `group creation preserves idempotency and never invents management permissions`() = runBlocking {
        login(); server.enqueue(json(item(conversation().replace("\"myRole\":\"owner\"", "\"myRole\":\"future\""))))
        val group = repository.createGroup("Команда", "Описание", listOf(OTHER), REQUEST)
        assertFalse(group.canManage)
        val body = wireJson.parseToJsonElement(take().body.readUtf8()).jsonObject
        assertEquals(REQUEST, body["clientRequestId"]!!.toString().trim('"')); assertTrue(body["memberIds"].toString().contains(OTHER))
    }
    @Test fun `attachment upload uses trusted constructed path and checks digest after finalize`() = runBlocking {
        login(); val bytes = "hello".toByteArray(); val digest = hash(bytes)
        server.enqueue(json("""{"item":${attachment("pending")},"uploadUrl":"/api/v1/conversations/$CHAT/attachments/$FILE/content"}"""))
        server.enqueue(json(item(attachment("pending", digest)))); server.enqueue(json(item(attachment("ready", digest))))
        val uploaded = repository.uploadAttachment(CHAT, "a.txt", "text/plain", bytes, REQUEST)
        assertEquals(digest, uploaded.checksum); assertEquals("ready", uploaded.status)
        take(); val request = take(); assertEquals("PUT", request.method); assertArrayEquals(bytes, request.body.readByteArray())
        assertEquals("Bearer access", request.getHeader("Authorization")); assertNull(request.getHeader("Cookie"))
        assertEquals("/api/v1/conversations/$CHAT/attachments/$FILE/finalize", take().path)
    }
    @Test fun `retry after lost finalize reuses the ready chat attachment without a second PUT`() = runBlocking {
        login()
        val bytes = "hello".toByteArray()
        val digest = hash(bytes)
        val path = "/api/v1/conversations/$CHAT/attachments/$FILE/content"
        val before = server.requestCount
        server.enqueue(json("""{"item":${attachment("pending")},"uploadUrl":"$path"}"""))
        server.enqueue(json(item(attachment("pending", digest))))
        server.enqueue(MockResponse().setSocketPolicy(okhttp3.mockwebserver.SocketPolicy.DISCONNECT_AFTER_REQUEST))
        assertFailure(FailureKind.NETWORK) { repository.uploadAttachment(CHAT, "a.txt", "text/plain", bytes, REQUEST) }
        val first = take()
        assertEquals("PUT", take().method)
        assertTrue(take().path!!.endsWith("/finalize"))
        server.enqueue(json("""{"item":${attachment("ready", digest)},"uploadUrl":"$path"}"""))
        server.enqueue(MockResponse().setResponseCode(409)) // PUT is rejected once the file is ready.
        val result = repository.uploadAttachment(CHAT, "a.txt", "text/plain", bytes, REQUEST)
        assertEquals(FILE, result.id)
        assertEquals(first.body.readUtf8(), take().body.readUtf8())
        assertEquals(4, server.requestCount - before)
    }
    @Test fun `completed chat upload with changed bytes cannot be reused or overwritten`() = runBlocking {
        login()
        val before = server.requestCount
        val path = "/api/v1/conversations/$CHAT/attachments/$FILE/content"
        server.enqueue(json("""{"item":${attachment("ready", hash("other".toByteArray()))},"uploadUrl":"$path"}"""))
        server.enqueue(MockResponse().setResponseCode(409))
        assertFailure(FailureKind.INVALID_RESPONSE) {
            repository.uploadAttachment(CHAT, "a.txt", "text/plain", "hello".toByteArray(), REQUEST)
        }
        assertEquals(1, server.requestCount - before)
    }
    @Test fun `CSV picker plain text MIME is normalized before init and checksum validation`() = runBlocking {
        login(); val bytes = "a,b\nc".toByteArray(); val digest = hash(bytes)
        fun csv(status: String, sum: String = "") = attachment(status, sum).replace("a.txt", "a.csv").replace("text/plain", "text/csv")
        server.enqueue(json("""{"item":${csv("pending")},"uploadUrl":"/api/v1/conversations/$CHAT/attachments/$FILE/content"}"""))
        server.enqueue(json(item(csv("pending", digest)))); server.enqueue(json(item(csv("ready", digest))))
        assertEquals("text/csv", repository.uploadAttachment(CHAT, "a.csv", "text/plain; charset=utf-8", bytes, REQUEST).mimeType)
        assertTrue(take().body.readUtf8().contains("text/csv"))
    }
    @Test fun `server supplied foreign upload URL never receives file or token`() = runBlocking {
        login(); val other = tlsServer()
        try {
            server.enqueue(json("""{"item":${attachment("pending")},"uploadUrl":"${other.url("/steal")}"}"""))
            assertFailure(FailureKind.INVALID_RESPONSE) { repository.uploadAttachment(CHAT, "a.txt", "text/plain", "hello".toByteArray(), REQUEST) }
            assertEquals(0, other.requestCount)
        } finally { other.shutdown() }
    }
    @Test fun `signed attachment download never forwards bearer or cookies even on same origin`() = runBlocking {
        login(); val bytes = "hello".toByteArray()
        server.enqueue(downloadResponse(server.url("/signed?capability=synthetic").toString()))
        server.enqueue(MockResponse().setBody("hello"))
        assertArrayEquals(bytes, repository.downloadAttachment(CHAT, attachmentModel(bytes)))
        take(); val download = take(); assertNull(download.getHeader("Authorization")); assertNull(download.getHeader("Cookie"))
    }
    @Test fun `signed cross origin HTTPS download retains hostname verification without sending JWT`() = runBlocking {
        login(); val other = tlsServer(); val bytes = "hello".toByteArray()
        try {
            server.enqueue(downloadResponse(other.url("/signed").toString())); other.enqueue(MockResponse().setBody("hello"))
            assertArrayEquals(bytes, repository.downloadAttachment(CHAT, attachmentModel(bytes)))
            val request = other.takeRequest(3, TimeUnit.SECONDS)!!
            assertNull(request.getHeader("Authorization")); assertNull(request.getHeader("Cookie"))
        } finally { other.shutdown() }
    }
    @Test fun `authenticated download requires exact resource content path`() = runBlocking {
        login(); val bytes = "hello".toByteArray()
        server.enqueue(downloadResponse("/api/v1/conversations/$CHAT/attachments/$FILE/content", true)); server.enqueue(MockResponse().setBody("hello"))
        assertArrayEquals(bytes, repository.downloadAttachment(CHAT, attachmentModel(bytes)))
        take(); assertEquals("Bearer access", take().getHeader("Authorization"))
        server.enqueue(downloadResponse("/api/v1/auth/me", true))
        assertFailure(FailureKind.INVALID_RESPONSE) { repository.downloadAttachment(CHAT, attachmentModel(bytes)) }
    }
    @Test fun `download rejects insecure URL redirect size mismatch and incorrect digest`() = runBlocking {
        login(); val bytes = "hello".toByteArray()
        server.enqueue(downloadResponse("http://localhost/unsafe"))
        assertFailure(FailureKind.INVALID_RESPONSE) { repository.downloadAttachment(CHAT, attachmentModel(bytes)) }
        server.enqueue(downloadResponse(server.url("/signed").toString())); server.enqueue(MockResponse().setResponseCode(302).setHeader("Location", "http://localhost/unsafe"))
        assertFailure(FailureKind.UNAVAILABLE) { repository.downloadAttachment(CHAT, attachmentModel(bytes)) }
        server.enqueue(downloadResponse(server.url("/signed").toString())); server.enqueue(MockResponse().setBody("toolong"))
        assertFailure(FailureKind.INVALID_RESPONSE) { repository.downloadAttachment(CHAT, attachmentModel(bytes)) }
        server.enqueue(downloadResponse(server.url("/signed").toString())); server.enqueue(MockResponse().setBody("other"))
        assertFailure(FailureKind.INVALID_RESPONSE) { repository.downloadAttachment(CHAT, attachmentModel(bytes)) }
    }
    @Test fun `signed object 401 cannot expire or refresh account session`() = runBlocking {
        login(); server.enqueue(downloadResponse(server.url("/signed").toString())); server.enqueue(MockResponse().setResponseCode(401))
        assertFailure(FailureKind.FORBIDDEN) { repository.downloadAttachment(CHAT, attachmentModel("hello".toByteArray())) }
        assertNotNull(repository.state.value.session); assertEquals(6, server.requestCount)
    }
    @Test fun `notification prefs use raw envelope and preserve external channel settings`() = runBlocking {
        login(); val raw = """{"invitation":true,"reminder":false,"recording":true,"summary":false,"email":true,"push":true}"""
        server.enqueue(json(raw)); val prefs = repository.notificationPreferences(); assertTrue(prefs.email); assertTrue(prefs.push)
        server.enqueue(json(raw)); assertEquals(prefs, repository.saveNotificationPreferences(prefs))
        take(); val request = take(); assertEquals("PUT", request.method); assertEquals(wireJson.parseToJsonElement(raw), wireJson.parseToJsonElement(request.body.readUtf8()))
    }
    @Test fun `current notification preferences load and save without removed summary field`() = runBlocking {
        login()
        val raw = """{"invitation":true,"reminder":false,"recording":true,"email":true,"push":true}"""
        server.enqueue(json(raw))
        val loaded = repository.notificationPreferences()
        assertNull(loaded.summary)
        assertTrue(loaded.email); assertTrue(loaded.push)
        assertEquals("GET", take().method)
        val changed = loaded.copy(invitation = false, reminder = true, recording = false)
        val savedRaw = """{"invitation":false,"reminder":true,"recording":false,"email":true,"push":true}"""
        server.enqueue(json(savedRaw))
        assertEquals(changed, repository.saveNotificationPreferences(changed))
        val request = take()
        assertEquals("PUT", request.method)
        assertEquals("/api/v1/notifications/preferences", request.path)
        assertEquals(wireJson.parseToJsonElement(savedRaw), wireJson.parseToJsonElement(request.body.readUtf8()))
        server.enqueue(json(savedRaw))
        assertEquals(changed, repository.notificationPreferences())
    }
    @Test fun `legacy summary preference is retained when supported by server`() = runBlocking {
        login()
        for (enabled in listOf(false, true)) {
            val raw = """{"invitation":true,"reminder":false,"recording":true,"summary":$enabled,"email":false,"push":true}"""
            server.enqueue(json(raw))
            val loaded = repository.notificationPreferences()
            assertEquals(enabled, loaded.summary)
            take()
            server.enqueue(json(raw))
            assertEquals(loaded, repository.saveNotificationPreferences(loaded))
            assertEquals(wireJson.parseToJsonElement(raw), wireJson.parseToJsonElement(take().body.readUtf8()))
        }
    }
    @Test fun `notification preferences still reject missing or malformed supported flags`() = runBlocking {
        login()
        val base = """{"invitation":true,"reminder":true,"recording":true,"email":false,"push":false}"""
        val keys = listOf("invitation", "reminder", "recording", "email", "push")
        for (key in keys) {
            val fields = wireJson.parseToJsonElement(base).jsonObject
            val absent = kotlinx.serialization.json.JsonObject(fields - key)
            server.enqueue(json(absent.toString()))
            assertFailure(FailureKind.INVALID_RESPONSE) { repository.notificationPreferences() }; take()
            for (invalid in listOf("null", "\"true\"", "1", "{}")) {
                val malformed = kotlinx.serialization.json.JsonObject(fields + (key to wireJson.parseToJsonElement(invalid)))
                server.enqueue(json(malformed.toString()))
                assertFailure(FailureKind.INVALID_RESPONSE) { repository.notificationPreferences() }; take()
            }
        }
        server.enqueue(json(base.dropLast(1) + ",\"summary\":null}"))
        assertFailure(FailureKind.INVALID_RESPONSE) { repository.notificationPreferences() }
    }
    @Test fun `notifications are account bound and cursor uses its own parameter`() = runBlocking {
        login(); val notification = """{"id":"$MESSAGE","userId":"$USER","type":"conference.soon","createdAt":"$AT","readAt":null,"payload":{"conferenceId":"$OTHER"}}"""
        server.enqueue(json("""{"items":[$notification],"unreadCount":1,"nextCursor":null}"""))
        assertEquals(OTHER, repository.notifications("cursor+/=").items.single().conferenceId)
        assertEquals("cursor+/=", take().requestUrl!!.queryParameter("cursor"))
        server.enqueue(json("""{"items":[${notification.replace(USER, OTHER)}],"unreadCount":1}"""))
        assertFailure(FailureKind.INVALID_RESPONSE) { repository.notifications() }
    }
    @Test fun `notification resource references retain recording transcript and summary destinations`() = runBlocking {
        login()
        val notification = """{"id":"$MESSAGE","userId":"$USER","type":"summary.ready","createdAt":"$AT","readAt":null,"payload":{"conferenceId":"$CHAT","recordingId":"$OTHER","transcriptId":"$MESSAGE","summaryId":"$USER"}}"""
        server.enqueue(json("""{"items":[$notification],"unreadCount":1,"nextCursor":null}"""))
        val item = repository.notifications().items.single()
        assertEquals(OTHER, item.recordingId); assertEquals(MESSAGE, item.transcriptId); assertEquals(USER, item.summaryId)
        take()
        server.enqueue(json("""{"items":[${notification.replace("\"recordingId\":\"$OTHER\"", "\"recordingId\":\"https://untrusted.invalid/record\"")}],"unreadCount":1}"""))
        assertFailure(FailureKind.INVALID_RESPONSE) { repository.notifications() }
    }
    @Test fun `folder candidate filters preserve mixed kinds and membership`() = runBlocking {
        login(); server.enqueue(json("""{"items":[{"type":"conversation","item":${conversation()},"inFolder":true}],"nextCursor":"next"}"""))
        val page = repository.folderItems(OTHER, FolderQuery(candidates = true, search = "Team"))
        assertTrue(page.items.single().inFolder); assertEquals(CHAT, page.items.single().id)
        val req = take(); assertEquals("/api/v1/folder-items", req.requestUrl!!.encodedPath); assertEquals(OTHER, req.requestUrl!!.queryParameter("folderId"))
    }
    @Test fun `meeting assignment lists membership and adds to the same personal folders`() = runBlocking {
        login()
        val folder = """{"id":"$OTHER","name":"Проект","position":0,"itemCount":1,"conversationCount":0,"conferenceCount":1}"""
        val assigned = folder.dropLast(1) + ""","contains":true}"""
        server.enqueue(json("""{"items":[$assigned]}"""))
        assertTrue(repository.foldersForMeeting(CHAT).single().contains)
        val list = take().requestUrl!!
        assertEquals("/api/v1/folders", list.encodedPath)
        assertEquals("conference", list.queryParameter("itemKind"))
        assertEquals(CHAT, list.queryParameter("itemId"))

        server.enqueue(json(item(folder)))
        assertEquals(OTHER, repository.setFolderItem(OTHER, "conference", CHAT, true).id)
        val put = take()
        assertEquals("PUT", put.method)
        assertEquals("/api/v1/folders/$OTHER/items/conference/$CHAT", put.path)
        assertEquals("Bearer access", put.getHeader("Authorization"))
    }
    @Test fun `event upgrade separates unsupported routes from temporary failures and detaches closed sockets`() = runBlocking {
        login()
        for ((code, retryable) in listOf(401 to false, 403 to false, 404 to false, 400 to false, 429 to true, 503 to true)) {
            server.enqueue(json("""{"ticket":"${"a".repeat(43)}"}"""))
            server.enqueue(MockResponse().setResponseCode(code))
            val session = repository.openUserEvents()
            val cause = withTimeout(3000) { session.events.receiveCatching().exceptionOrNull() }
            assertTrue(cause is UserEventsDisconnected)
            assertEquals("HTTP $code", retryable, (cause as UserEventsDisconnected).retryable)
            assertEquals(code == 429, cause.rateLimited)
            withTimeout(3000) { while (repository.socketOwner("userEvents") === session) kotlinx.coroutines.delay(5) }
        }
    }

    @Test fun `server policy is terminal but interrupted event stream is recoverable`() = runBlocking {
        login()
        for ((code, retryable) in listOf(1008 to false, 1011 to true)) {
            server.enqueue(json("""{"ticket":"${"a".repeat(43)}"}"""))
            server.enqueue(MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) { webSocket.close(code, "fixture") }
            }))
            val session = repository.openUserEvents()
            assertEquals("connected", withTimeout(3000) { session.events.receive() }.type)
            val cause = withTimeout(3000) { session.events.receiveCatching().exceptionOrNull() }
            assertTrue(cause is UserEventsDisconnected)
            assertEquals(retryable, (cause as UserEventsDisconnected).retryable)
            withTimeout(3000) { while (repository.socketOwner("userEvents") === session) kotlinx.coroutines.delay(5) }
        }
    }

    @Test fun `event backlog is bounded and requests reconciliation after overflow`() = runBlocking {
        login()
        server.enqueue(json("""{"ticket":"${"a".repeat(43)}"}"""))
        server.enqueue(MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) { repeat(65) { webSocket.send(event()) } }
        }))
        val session = repository.openUserEvents()
        withTimeout(3000) { while (repository.socketOwner("userEvents") === session) kotlinx.coroutines.delay(5) }
        assertEquals("connected", session.events.receive().type)
        repeat(63) { assertEquals("message.created", session.events.receive().type) }
        val cause = session.events.receiveCatching().exceptionOrNull()
        assertTrue(cause is UserEventsDisconnected && cause.retryable)
    }

    @Test fun `closed event streams detach without dropping their replacement`() = runBlocking {
        login()
        suspend fun open(): UserEvents {
            server.enqueue(json("""{"ticket":"${"a".repeat(43)}"}"""))
            server.enqueue(MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
                override fun onClosing(webSocket: WebSocket, code: Int, reason: String) { webSocket.close(code, reason) }
            }))
            val session = repository.openUserEvents()
            assertEquals("connected", withTimeout(3000) { session.events.receive() }.type)
            return session
        }
        val first = open()
        val second = open()
        first.close()
        assertSame(second, repository.socketOwner("userEvents"))
        second.close()
        assertNull("Closed event stream must not be owned by the process", repository.socketOwner("userEvents"))
    }

    @Test fun `global socket uses only ticket without conference subprotocol and closes on logout`() = runBlocking {
        login(); server.enqueue(json("""{"ticket":"${"a".repeat(43)}"}"""))
        server.enqueue(MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) { webSocket.send(event()) }
            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) { webSocket.close(code, reason) }
        }))
        val events = repository.openUserEvents()
        assertEquals("connected", withTimeout(3000) { events.events.receive() }.type)
        assertEquals(CHAT, withTimeout(3000) { events.events.receive() }.conversationId)
        assertEquals("/api/v1/ws-ticket", take().path)
        val socket = take(); assertEquals("/api/v1/ws", socket.requestUrl!!.encodedPath)
        assertNull(socket.getHeader("Authorization")); assertNull(socket.getHeader("Cookie")); assertNull(socket.getHeader("Sec-WebSocket-Protocol"))
        server.enqueue(json("""{"status":"success"}""")); repository.logout()
        assertTrue(withTimeout(1000) { events.events.receiveCatching().isClosed })
    }
    @Test fun `global event rejects malformed envelope but ignores untrusted message text`() {
        val parsed = decodeUserEvent(event())
        assertEquals(CHAT, parsed.conversationId); assertEquals("message.created", parsed.type)
        for (bad in listOf(event().replace("\"version\":1", "\"version\":2"), event().replace(CHAT, "../../auth"), "[1]", "a".repeat(131073))) {
            try { decodeUserEvent(bad); fail("Malformed event accepted") } catch (_: InvalidContract) { }
        }
    }
    @Test fun `push registration response and 204 revocation have no token exposure`() = runBlocking {
        login(); server.enqueue(json("""{"item":{"id":"$OTHER","platform":"android","provider":"http"}}"""))
        assertEquals(OTHER, repository.registerPushDevice("synthetic-fcm-registration").id); take()
        server.enqueue(MockResponse().setResponseCode(204)); repository.revokePushDevice(OTHER)
        assertEquals("DELETE", take().method)
    }

    @Test fun encryptedChatDoesNotFallbackOrLeakSensitiveSearchAndFiles() = runBlocking {
        var pinned = false
        var operation = ""
        val engine = object : SecureEngine {
            override fun reset() = Unit
            override fun protected(scope: SessionScope, id: String, enabled: Boolean): Boolean {
                if (enabled) pinned = true
                return pinned
            }
            override suspend fun call(origin: String, userId: String, op: String, args: JsonObject, http: EngineHttp): JsonObject {
                operation = op
                assertEquals(USER, userId); assertEquals(CHAT, args.string("conversation"))
                throw AppFailure(FailureKind.CONFLICT, "Нет устройства")
            }
        }
        repository = DefaultFoundationRepository(MessagingProfiles(), MessagingCredentials(), MeetSpaceApi(client), engine)
        login()
        server.enqueue(json(item(conversation().dropLast(1) + ""","e2eeEnabled":true}""")))
        assertFailure(FailureKind.CONFLICT) { repository.sendMessage(CHAT, ChatMessageInput(REQUEST, "Секрет")) }
        assertEquals("/api/v1/conversations/$CHAT", take().path)
        assertEquals("send", operation)
        assertTrue(pinned)
        assertFailure(FailureKind.FORBIDDEN) { repository.searchMessages(CHAT, "Секрет") }
        val count = server.requestCount
        assertFailure(FailureKind.CONFLICT) { repository.sendMessage(CHAT, ChatMessageInput(REQUEST, "Секрет")) }
        assertEquals(count, server.requestCount)
        val pending = attachment("pending").replace("a.txt","encrypted.bin")
            .replace("text/plain","application/octet-stream").replace("\"size\":5","\"size\":21")
        server.enqueue(json("""{"item":$pending,"uploadUrl":"/api/v1/conversations/$CHAT/attachments/$FILE/content"}"""))
        assertFailure(FailureKind.CONFLICT) { repository.uploadAttachment(CHAT, "Секрет.txt", "text/plain", "12345".toByteArray(), REQUEST) }
        val init = take().body.readUtf8()
        assertTrue(init.contains("encrypted.bin") && init.contains("\"size\":21"))
        assertFalse(init.contains("Секрет") || init.contains("12345"))
        assertEquals(count + 1, server.requestCount)
    }

    @Test fun qrSessionIsAdoptedOnlyAfterTheEngineConfirmsLogin() = runBlocking {
        var verified = false
        val engine = object : SecureEngine {
            override fun reset() = Unit
            override suspend fun call(origin: String, userId: String, op: String, args: JsonObject, http: EngineHttp): JsonObject {
                assertEquals("finish", op); assertTrue(userId.isEmpty())
                val result = http(buildJsonObject {
                    put("method","POST"); put("origin",origin); put("userId",userId)
                    put("path","/auth/qr/finish"); put("public",true); put("body",buildJsonObject {})
                })
                if (!verified) throw AppFailure(FailureKind.FORBIDDEN, "Подтверждение не удалось.")
                return result.getValue("body").jsonObject
            }
        }
        val credentials = MessagingCredentials()
        repository = DefaultFoundationRepository(MessagingProfiles(), credentials, MeetSpaceApi(client), engine)
        fun finish() {
            server.enqueue(json("""{"version":"dev","commit":"unknown","buildTime":"unknown"}"""))
            server.enqueue(json("""{"status":"success","accessToken":"access","tokenType":"Bearer","expiresIn":3600,"user":{"id":"$USER","email":"test@example.com","displayName":"Test"}}""")
                .addHeader("Set-Cookie", "$SESSION_COOKIE=cookie; Path=$AUTH_PATH; Secure; HttpOnly; Max-Age=3600"))
        }
        finish()
        assertFailure(FailureKind.FORBIDDEN) { repository.deviceAction(DeviceAction.FINISH, origin) }
        assertNull(repository.state.value.session)
        assertNull(credentials.read(SessionScope(origin, USER)))
        take(); val first = take()
        assertEquals(origin, first.getHeader("Origin")); assertNull(first.getHeader("Authorization")); assertNull(first.getHeader("Cookie"))
        verified = true
        finish()
        server.enqueue(json("""{"status":"success","user":{"id":"$USER","email":"test@example.com","displayName":"Test","isAdmin":false}}"""))
        server.enqueue(json("""{"status":"success","buildVersion":"dev","capabilities":{"recordingModes":[]}}"""))
        repository.deviceAction(DeviceAction.FINISH, origin)
        assertEquals(USER, repository.state.value.session?.user?.id)
        assertEquals(origin, repository.state.value.selectedProfile?.origin)
        assertNotNull(credentials.read(SessionScope(origin, USER)))
    }


    private fun tlsServer() = MockWebServer().apply { useHttps(certificates.sslSocketFactory(), false); start() }
    private suspend fun login() {
        server.enqueue(json("""{"version":"dev","commit":"unknown","buildTime":"unknown"}""")); repository.addServer(origin)
        server.enqueue(json("""{"status":"success","accessToken":"access","tokenType":"Bearer","expiresIn":3600,"user":{"id":"$USER","email":"test@example.com","displayName":"Test"}}""")
            .addHeader("Set-Cookie", "$SESSION_COOKIE=cookie; Path=$AUTH_PATH; Secure; HttpOnly; Max-Age=3600"))
        server.enqueue(json("""{"status":"success","user":{"id":"$USER","email":"test@example.com","displayName":"Test","isAdmin":false}}"""))
        server.enqueue(json("""{"status":"success","buildVersion":"dev","capabilities":{"liveCaptions":false,"transcription":false,"aiSummary":false,"semanticSearch":false,"meetingAnalytics":false,"recordingModes":["composite"]}}"""))
        repository.login("test@example.com", "synthetic"); repeat(4) { take() }
    }
    private suspend fun assertFailure(kind: FailureKind, call: suspend () -> Any?) {
        try { call(); fail("Expected failure") } catch (failure: AppFailure) { assertEquals(kind, failure.kind) }
    }
    private fun take(): RecordedRequest = server.takeRequest(3, TimeUnit.SECONDS) ?: error("Missing request")
    private fun json(body: String) = MockResponse().setHeader("Content-Type", "application/json").setBody(body)
    private fun item(body: String) = """{"status":"success","item":$body}"""
    private fun downloadResponse(url: String, authenticated: Boolean = false) = json("""{"url":"$url","expiresAt":"${Instant.now().plusSeconds(120)}","authenticated":$authenticated}""")
    private fun conversation() = """{"id":"$CHAT","type":"group","name":"Team","description":"","myRole":"owner","memberCount":2,"preview":"","unreadCount":3,"notificationsEnabled":true,"createdAt":"$AT","updatedAt":"$AT"}"""
    private fun message() = """{"id":"$MESSAGE","conversationId":"$CHAT","senderId":"$USER","senderName":"Test","clientRequestId":"$REQUEST","text":"Привет","sequence":"9","version":1,"createdAt":"$AT","updatedAt":"$AT","deletedAt":null,"replyTo":null,"attachments":null}"""
    private fun attachment(status: String, digest: String = "") = """{"id":"$FILE","conversationId":"$CHAT","filename":"a.txt","mimeType":"text/plain","size":5,"status":"$status","checksum":"$digest"}"""
    private fun attachmentModel(bytes: ByteArray) = ChatAttachment(FILE, CHAT, "a.txt", "text/plain", bytes.size.toLong(), "attached", hash(bytes))
    private fun hash(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
    private fun event() = """{"version":1,"id":"$MESSAGE","type":"message.created","timestamp":"$AT","conferenceId":"","data":{"conversationId":"$CHAT","message":{"text":"untrusted content"}}}"""
    companion object {
        private const val CHAT = "11111111-1111-4111-8111-111111111111"
        private const val USER = "22222222-2222-4222-8222-222222222222"
        private const val OTHER = "33333333-3333-4333-8333-333333333333"
        private const val MESSAGE = "44444444-4444-4444-8444-444444444444"
        private const val REQUEST = "55555555-5555-4555-8555-555555555555"
        private const val FILE = "66666666-6666-4666-8666-666666666666"
        private const val AT = "2026-10-11T10:00:00Z"
    }
}
private class MessagingProfiles : ProfileStore {
    private var value = PersistedSettings()
    override suspend fun read() = value
    override suspend fun write(settings: PersistedSettings) { value = settings }
}
private class MessagingCredentials : CredentialStore {
    private val values = mutableMapOf<SessionScope, StoredCredential>()
    override suspend fun read(scope: SessionScope) = values[scope]
    override suspend fun write(scope: SessionScope, credential: StoredCredential) { values[scope] = credential }
    override suspend fun delete(scope: SessionScope) { values.remove(scope) }
}

// Check the strong edge directly. The VM may postpone GC even after the owner has let go.
internal fun DefaultFoundationRepository.socketOwner(name: String): Any? {
    val field = javaClass.getDeclaredField(name).apply { isAccessible = true }.get(this)
    return (field as java.util.concurrent.atomic.AtomicReference<*>).get()
}
