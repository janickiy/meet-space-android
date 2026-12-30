package com.meetspace.core.data

import com.meetspace.core.model.AppFailure
import com.meetspace.core.model.FailureKind
import com.meetspace.core.model.ProfileBioValidation
import com.meetspace.core.model.ServerProfile
import com.meetspace.core.model.ThemeMode
import java.net.InetAddress
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class FoundationRepositoryTest {
    private lateinit var server: MockWebServer
    private lateinit var serverCertificates: HandshakeCertificates
    private lateinit var clientCertificates: HandshakeCertificates
    private lateinit var api: MeetSpaceApi
    private lateinit var origin: String
    private lateinit var preferences: MemoryProfileStore
    private lateinit var credentials: MemoryCredentialStore
    private lateinit var repository: DefaultFoundationRepository

    @Before fun setup() {
        val certificate = HeldCertificate.Builder().addSubjectAlternativeName("localhost").build()
        serverCertificates = HandshakeCertificates.Builder().heldCertificate(certificate).build()
        clientCertificates = HandshakeCertificates.Builder().addTrustedCertificate(certificate.certificate).build()
        server = MockWebServer().apply {
            useHttps(serverCertificates.sslSocketFactory(), false)
            start()
        }
        origin = server.url("/").toString().removeSuffix("/")
        api = MeetSpaceApi(OkHttpClient.Builder()
            .sslSocketFactory(clientCertificates.sslSocketFactory(), clientCertificates.trustManager)
            .callTimeout(5, TimeUnit.SECONDS).build())
        preferences = MemoryProfileStore()
        credentials = MemoryCredentialStore()
        repository = newRepository()
    }

    @After fun cleanup() { server.shutdown() }

    @Test fun `TLS verifies both trust and hostname for the selected server`() = runBlocking {
        val platformTrust = DefaultFoundationRepository(preferences, credentials, MeetSpaceApi())
        assertEquals(FailureKind.TLS, failure { platformTrust.addServer(origin) }.kind)
        val differentHost = server.url("/").newBuilder().host("127.0.0.1").build().toString().removeSuffix("/")
        assertEquals(FailureKind.TLS, failure { repository.addServer(differentHost) }.kind)
        assertTrue(preferences.value.profiles.isEmpty())
        assertEquals(0, server.requestCount)

        enqueueVersion()
        assertEquals(origin, repository.addServer(origin).origin)
        assertEquals(1, server.requestCount)
    }

    @Test fun `registration creates account then obtains a real isolated session`() = runBlocking {
        enqueueVersion(); repository.addServer(origin)
        server.enqueue(json(ME, 201).addHeader("Set-Cookie", "$SESSION_COOKIE=untrusted-registration-cookie; Path=$AUTH_PATH; Secure; HttpOnly; Max-Age=3600"))
        enqueueLogin("first-access", "first-cookie"); enqueueMe(); enqueueCapabilities()
        val result = repository.register("  Test User  ", " TEST@EXAMPLE.COM ", "synthetic-password")
        assertTrue(result.signedIn)
        assertEquals("user-a", result.user.id)
        assertNotNull(repository.state.value.session)
        assertEquals("first-cookie", credentials.values.values.single().value)
        take()
        val registration = take()
        assertEquals("$AUTH_PATH/register", registration.path)
        assertNull(registration.getHeader("Authorization")); assertNull(registration.getHeader("Cookie"))
        val payload = registration.body.readUtf8()
        assertTrue(payload.contains("\"displayName\":\"Test User\""))
        assertTrue(payload.contains("\"email\":\"test@example.com\""))
        val login = take()
        assertEquals("$AUTH_PATH/login", login.path)
        assertNull(login.getHeader("Cookie")); assertNull(login.getHeader("Authorization"))
    }

    @Test fun `duplicate registration stops before login and does not expose server diagnostics`() = runBlocking {
        enqueueVersion(); repository.addServer(origin)
        server.enqueue(json("{\"message\":\"private database constraint\"}", 409))
        val error = failure { repository.register("Test", "test@example.com", "synthetic-password") }
        assertEquals(FailureKind.CONFLICT, error.kind)
        assertTrue(error.message.contains("уже существует"))
        assertFalse(error.message.contains("private"))
        assertEquals(2, server.requestCount)
        assertNull(repository.state.value.session)
        assertTrue(credentials.values.isEmpty())
    }

    @Test fun `registration requiring email verification skips automatic login`() = runBlocking {
        enqueueVersion()
        repository.addServer(origin)
        take()
        server.enqueue(json(ME.replace("\"isAdmin\":false", "\"isAdmin\":false,\"emailVerificationRequired\":true"), 201))
        server.enqueue(json("{}", 403))

        val result = repository.register("Test", "test@example.com", "synthetic-password")

        assertEquals("$AUTH_PATH/register", take().path)
        assertEquals(2, server.requestCount)
        assertFalse(result.signedIn)
        assertNull(result.signInFailure)
        assertNull(repository.state.value.session)
        assertTrue(credentials.values.isEmpty())
    }

    @Test fun `adding account awaiting email verification keeps the current session`() = runBlocking {
        connectAndLogin()
        repeat(4) { take() }
        val before = repository.state.value
        enqueueVersion()
        server.enqueue(json(ME.replace("user-a", "user-b").replace("test@example.com", "other@example.com")
            .replace("\"isAdmin\":false", "\"isAdmin\":false,\"emailVerificationRequired\":true"), 201))
        server.enqueue(json("{}", 403))

        val result = repository.addAccount(origin, "other@example.com", "synthetic-password", "Other")

        assertFalse(result.signedIn)
        assertEquals("user-b", result.user.id)
        assertEquals(before, repository.state.value)
        assertEquals("first-cookie", credentials.values.values.single().value)
        assertEquals("/version", take().path)
        assertEquals("$AUTH_PATH/register", take().path)
        assertEquals(6, server.requestCount)
    }

    @Test fun `created account is distinguished from a failed follow-up login`() = runBlocking {
        enqueueVersion(); repository.addServer(origin)
        server.enqueue(json(ME, 201)); server.enqueue(json("{}", 503))
        val result = repository.register("Test", "test@example.com", "synthetic-password")
        assertFalse(result.signedIn)
        assertEquals("user-a", result.user.id)
        assertNotNull(result.signInFailure)
        assertEquals(3, server.requestCount)
        assertNull(repository.state.value.session)
        assertTrue(credentials.values.isEmpty())
    }

    @Test fun `registration does not authenticate another account returned by login`() = runBlocking {
        enqueueVersion(); repository.addServer(origin)
        server.enqueue(json(ME, 201)); enqueueLogin("wrong-access", "wrong-cookie", "user-b")
        val result = repository.register("Test", "test@example.com", "synthetic-password")
        assertFalse(result.signedIn)
        assertNull(repository.state.value.session)
        assertTrue(credentials.values.isEmpty())
        assertEquals(3, server.requestCount)
    }

    @Test fun `registration rejects invalid input before posting any credentials`() = runBlocking {
        enqueueVersion(); repository.addServer(origin)
        listOf(Triple("", "test@example.com", "synthetic-password"), Triple("Test", "invalid-email", "synthetic-password"),
            Triple("Test", "test@example.com", "short"), Triple("😀".repeat(101), "test@example.com", "synthetic-password"))
            .forEach { (name, email, password) ->
                assertEquals(FailureKind.VALIDATION, failure { repository.register(name, email, password) }.kind)
            }
        assertEquals(1, server.requestCount)
    }

    @Test fun `registration requires successful public version before posting`() = runBlocking {
        preferences.value = PersistedSettings(listOf(ServerProfile("saved-profile", origin)), "saved-profile")
        server.enqueue(json("{}", 503))
        assertEquals(FailureKind.UNAVAILABLE, failure { repository.register("Test", "test@example.com", "synthetic-password") }.kind)
        assertEquals("/version", take().path)
        assertEquals(1, server.requestCount)
        assertNull(repository.state.value.session)
    }

    @Test fun `malformed or incorrect status registration is never treated as an account session`() = runBlocking {
        enqueueVersion(); repository.addServer(origin)
        server.enqueue(json("{\"status\":\"success\"}", 201))
        assertEquals(FailureKind.INVALID_RESPONSE, failure { repository.register("Test", "test@example.com", "synthetic-password") }.kind)
        server.enqueue(json(ME, 200))
        assertEquals(FailureKind.INVALID_RESPONSE, failure { repository.register("Test", "test@example.com", "synthetic-password") }.kind)
        assertNull(repository.state.value.session)
        assertTrue(credentials.values.isEmpty())
        assertEquals(3, server.requestCount)
    }

    @Test fun `server registration policy is respected without refresh or login`() = runBlocking {
        enqueueVersion(); repository.addServer(origin)
        server.enqueue(json("{\"message\":\"private policy\"}", 403))
        assertEquals(FailureKind.FORBIDDEN, failure { repository.register("Test", "test@example.com", "synthetic-password") }.kind)
        assertEquals(2, server.requestCount)
        assertNull(repository.state.value.session)
    }

    @Test fun `registration cannot silently replace an authenticated account`() = runBlocking {
        connectAndLogin()
        assertEquals(FailureKind.CONFLICT, failure { repository.register("Other", "other@example.com", "synthetic-password") }.kind)
        assertEquals(4, server.requestCount)
        assertEquals("user-a", repository.state.value.session!!.user.id)
    }

    @Test fun `login proves account and capabilities then stores only scoped session cookie`() = runBlocking {
        enqueueVersion()
        val profile = repository.addServer(origin)
        enqueueLogin("first-access", "first-cookie")
        enqueueMe()
        enqueueCapabilities()
        repository.login(" TEST@EXAMPLE.COM ", "synthetic-password")
        val session = repository.state.value.session!!
        assertEquals("user-a", session.user.id)
        assertTrue(session.supportsPersistentSession)
        assertTrue(session.capabilities.recordingModes.contains("composite"))
        assertEquals("first-cookie", credentials.values[SessionScope(origin, "user-a")]!!.value)
        assertEquals(profile.id, preferences.value.selectedProfileId)
        assertEquals("user-a", preferences.value.profiles.single().accountId)
        assertFalse(repository.state.value.toString().contains("first-access"))
        assertFalse(preferences.value.toString().contains("first-cookie"))
        val version = take()
        assertEquals("/version", version.path)
        assertNull(version.getHeader("Authorization")); assertNull(version.getHeader("Cookie"))
        val login = take()
        assertEquals("$AUTH_PATH/login", login.path)
        assertNull(login.getHeader("Authorization")); assertNull(login.getHeader("Cookie"))
        assertTrue(login.body.readUtf8().contains("test@example.com"))
        val me = take()
        assertEquals("Bearer first-access", me.getHeader("Authorization"))
        assertEquals("$SESSION_COOKIE=first-cookie", me.getHeader("Cookie"))
        val capabilities = take()
        assertEquals("Bearer first-access", capabilities.getHeader("Authorization"))
        assertNull(capabilities.getHeader("Cookie"))
    }

    @Test fun `login accepts current server without retired AI capability flags`() = runBlocking {
        enqueueVersion(); repository.addServer(origin)
        enqueueLogin("first-access", "first-cookie"); enqueueMe()
        server.enqueue(json(CURRENT_CAPABILITIES))
        repository.login("test@example.com", "synthetic-password")

        val session = repository.state.value.session!!
        assertTrue(session.supportsPersistentSession)
        assertEquals("first-cookie", credentials.values.values.single().value)
        assertEquals(listOf("composite", "individual_tracks"), session.capabilities.recordingModes)
        assertEquals("20261030-eb18a39", session.capabilities.buildVersion)
        with(session.capabilities) {
            assertFalse(liveCaptions); assertFalse(transcription); assertFalse(aiSummary)
            assertFalse(semanticSearch); assertFalse(meetingAnalytics)
        }
    }

    @Test fun `saved session restores when server removes optional capability flags`() = runBlocking {
        connectAndLogin()
        val restored = newRepository()
        enqueueVersion(); enqueueLogin("renewed-access", "rotated-cookie"); enqueueMe()
        server.enqueue(json(CURRENT_CAPABILITIES))
        restored.restore()

        assertEquals("user-a", restored.state.value.session!!.user.id)
        assertEquals("rotated-cookie", credentials.values.values.single().value)
        assertEquals(listOf("composite", "individual_tracks"), restored.state.value.session!!.capabilities.recordingModes)
    }

    @Test fun `profile patches both edited fields restores bio and clears it independently`() = runBlocking {
        connectAndLogin(bio = "")
        repeat(4) { take() }
        assertEquals("", repository.state.value.session!!.user.bio)
        val input = "🙂".repeat(497) + "\r\n\t "
        val saved = "🙂".repeat(497) + "\n\t "
        assertEquals(500, ProfileBioValidation.characterCount(input))
        assertEquals(saved, ProfileBioValidation.fit(input + "🙂"))
        assertEquals("🙂", ProfileBioValidation.fit("\u0000\uD800🙂"))

        server.enqueue(json(profileBody("Новое имя", saved)))
        val updated = repository.updateAccountProfile(" Новое имя ", input)
        assertEquals(saved, updated.bio)
        assertEquals("Новое имя", repository.state.value.selectedProfile!!.accountName)
        val patch = take()
        assertEquals("PATCH", patch.method)
        assertEquals("$AUTH_PATH/me", patch.path)
        assertEquals("Bearer first-access", patch.getHeader("Authorization"))
        assertEquals("""{"displayName":"Новое имя","bio":${JsonPrimitive(saved)}}""", patch.body.readUtf8())
        assertFalse(preferences.value.toString().contains(saved))

        val restored = newRepository()
        enqueueVersion(); enqueueLogin("renewed-access", "rotated-cookie")
        server.enqueue(json(profileBody("Новое имя", saved))); enqueueCapabilities()
        restored.restore()
        repeat(4) { take() }
        assertEquals(saved, restored.state.value.session!!.user.bio)

        server.enqueue(json(profileBody("Новое имя", "")))
        assertEquals("", restored.updateAccountProfile(null, "").bio)
        assertEquals("""{"bio":""}""", take().body.readUtf8())
        assertEquals("Новое имя", restored.state.value.session!!.user.displayName)
    }

    @Test fun `profile rejects overlong invalid or unconfirmed bio without changing the active account`() = runBlocking {
        connectAndLogin(bio = "Исходный текст")
        repeat(4) { take() }
        val before = server.requestCount
        listOf("🙂".repeat(501), "text\u0000", "\uD800").forEach {
            assertEquals(FailureKind.VALIDATION, failure { repository.updateAccountProfile(null, it) }.kind)
        }
        assertEquals(before, server.requestCount)

        server.enqueue(json(ME))
        assertEquals(FailureKind.INVALID_RESPONSE, failure { repository.updateAccountProfile(null, "Изменение") }.kind)
        assertEquals("""{"bio":"Изменение"}""", take().body.readUtf8())
        assertEquals("Исходный текст", repository.state.value.session!!.user.bio)
    }

    @Test fun `an older server still accepts name changes when the bio field is absent`() = runBlocking {
        connectAndLogin()
        repeat(4) { take() }
        assertNull(repository.state.value.session!!.user.bio)
        val before = server.requestCount
        assertEquals(FailureKind.INCOMPATIBLE_SERVER, failure { repository.updateAccountProfile(null, "Текст") }.kind)
        assertEquals(before, server.requestCount)

        server.enqueue(json(ME.replace("\"Test\"", "\"New name\"")))
        assertEquals("New name", repository.updateAccountProfile("New name", null).displayName)
        assertEquals("""{"displayName":"New name"}""", take().body.readUtf8())
    }

    @Test fun `registered login still rejects an empty email in the server response`() = runBlocking {
        enqueueVersion(); repository.addServer(origin)
        server.enqueue(json(loginBody("first-access").replace("test@example.com", "")))
        assertEquals(FailureKind.INVALID_RESPONSE, failure { repository.login("test@example.com", "synthetic-password") }.kind)
        assertNull(repository.state.value.session)
        assertTrue(credentials.values.isEmpty())
    }
    @Test fun `explicit legacy capability values and unknown future fields remain supported`() = runBlocking {
        enqueueVersion(); repository.addServer(origin)
        enqueueLogin("first-access", "first-cookie"); enqueueMe()
        server.enqueue(json(CAPABILITIES.replace(":false", ":true")
            .replace("\"capabilities\":{", "\"capabilities\":{\"futureFeature\":true,")))
        repository.login("test@example.com", "synthetic-password")
        with(repository.state.value.session!!.capabilities) {
            assertTrue(liveCaptions); assertTrue(transcription); assertTrue(aiSummary)
            assertTrue(semanticSearch); assertTrue(meetingAnalytics)
        }
    }

    @Test fun `optional capability defaults do not bypass malformed contract validation`() = runBlocking {
        enqueueVersion(); repository.addServer(origin)
        listOf(
            CURRENT_CAPABILITIES.replace("\"success\"", "\"error\""),
            CURRENT_CAPABILITIES.replace("\"recordingModes\":[\"composite\",\"individual_tracks\"]", "\"liveCaptions\":false"),
            CURRENT_CAPABILITIES.replace("\"capabilities\":{", "\"capabilities\":{\"liveCaptions\":null,"),
            CURRENT_CAPABILITIES.replace("\"capabilities\":{", "\"capabilities\":{\"transcription\":\"yes\","),
            CURRENT_CAPABILITIES.replace("\"recordingModes\":[\"composite\",\"individual_tracks\"]", "\"recordingModes\":null"),
        ).forEach { body ->
            enqueueLogin("first-access", "first-cookie"); enqueueMe(); server.enqueue(json(body))
            assertEquals(FailureKind.INVALID_RESPONSE, failure { repository.login("test@example.com", "synthetic-password") }.kind)
            assertNull(repository.state.value.session)
            assertTrue(credentials.values.isEmpty())
        }
    }

    @Test fun `restart refreshes saved session without persisting bearer token or password`() = runBlocking {
        connectAndLogin()
        repeat(4) { take() }
        val restored = newRepository()
        enqueueVersion()
        enqueueLogin("renewed-access", "rotated-cookie")
        enqueueMe(); enqueueCapabilities()
        restored.restore()
        assertEquals("user-a", restored.state.value.session!!.user.id)
        assertEquals("rotated-cookie", credentials.values.values.single().value)
        assertEquals("/version", take().path)
        val refresh = take()
        assertEquals("$AUTH_PATH/refresh", refresh.path)
        assertEquals("$SESSION_COOKIE=first-cookie", refresh.getHeader("Cookie"))
        assertNull(refresh.getHeader("Authorization"))
        assertEquals("Bearer renewed-access", take().getHeader("Authorization"))
    }

    @Test fun `account registration date comes from authenticated me and malformed dates do not prevent login`() = runBlocking {
        enqueueVersion(); repository.addServer(origin)
        for (date in listOf("2026-10-03T16:17:00Z", "invalid-date")) {
            enqueueLogin("test-access", "test-cookie")
            server.enqueue(json(ME.replace("\"isAdmin\":false", "\"isAdmin\":false,\"createdAt\":\"$date\"")))
            enqueueCapabilities()
            repository.login("test@example.com", "synthetic-password")
            assertEquals(if (date == "invalid-date") null else date, repository.state.value.session!!.user.createdAt)
        }
    }

    @Test fun `401 refreshes once and retries the safe GET with new token`() = runBlocking {
        enqueueVersion(); repository.addServer(origin)
        enqueueLogin("expired-access", "first-cookie")
        server.enqueue(json("{}", 401))
        enqueueLogin("refreshed-access", "fresh-cookie")
        enqueueMe(); enqueueCapabilities()
        repository.login("test@example.com", "synthetic-password")
        assertNotNull(repository.state.value.session)
        assertEquals(6, server.requestCount)
        repeat(3) { take() }
        val refresh = take()
        assertEquals("$AUTH_PATH/refresh", refresh.path)
        assertNull(refresh.getHeader("Authorization"))
        assertEquals("$SESSION_COOKIE=first-cookie", refresh.getHeader("Cookie"))
        assertEquals("Bearer refreshed-access", take().getHeader("Authorization"))
    }

    @Test fun `a second 401 stops without a refresh loop`() = runBlocking {
        enqueueVersion(); repository.addServer(origin)
        enqueueLogin("expired-access", "first-cookie")
        server.enqueue(json("{}", 401))
        enqueueLogin("also-expired", "fresh-cookie")
        server.enqueue(json("{}", 401))
        assertEquals(FailureKind.INVALID_CREDENTIALS, failure { repository.login("test@example.com", "synthetic-password") }.kind)
        assertEquals(5, server.requestCount)
        assertNull(repository.state.value.session)
        assertTrue(credentials.values.isEmpty())
    }

    @Test fun `403 is final and has a safe user message`() = runBlocking {
        enqueueVersion(); repository.addServer(origin)
        enqueueLogin("first-access", "first-cookie")
        server.enqueue(json("{\"message\":\"private server diagnostic\"}", 403))
        val error = failure { repository.login("test@example.com", "synthetic-password") }
        assertEquals(FailureKind.FORBIDDEN, error.kind)
        assertFalse(error.message.contains("private"))
        assertEquals(3, server.requestCount)
        assertNull(repository.state.value.session)
    }

    @Test fun `QR start recovers a dropped version probe on a fresh connection`() = runBlocking {
        server.protocols = listOf(Protocol.HTTP_1_1)
        val engine = object : SecureEngine {
            override fun reset() = Unit
            override suspend fun call(origin: String, userId: String, op: String, args: JsonObject, http: EngineHttp): JsonObject {
                assertEquals("begin", op)
                val result = http(qrStartRequest(origin, userId))
                assertEquals(JsonPrimitive(201), result["status"])
                return buildJsonObject { put("qr", "test-qr") }
            }
        }
        repository = DefaultFoundationRepository(preferences, credentials, api, engine)
        enqueueVersion()
        repository.addServer(origin)
        assertEquals(0, take().sequenceNumber)
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST))
        enqueueVersion()
        server.enqueue(json("{}", 201))

        assertEquals("test-qr", repository.deviceAction(DeviceAction.BEGIN, origin).qr)
        val probes = listOf(take(), take())
        assertEquals(listOf(1, 0), probes.map { it.sequenceNumber })
        for (request in probes) {
            assertEquals("GET", request.method)
            assertEquals("/version", request.path)
            assertNull(request.getHeader("Authorization"))
            assertNull(request.getHeader("Cookie"))
        }
        val start = take()
        assertEquals("POST", start.method)
        assertEquals("/api/v1/auth/qr/start", start.path)
        assertEquals(4, server.requestCount)
    }

    @Test fun `initial version probe stops after two dropped connections`() = runBlocking {
        // MockWebServer listens on one loopback address. Keep the second attempt on
        // that listener even if localhost also resolves to another address family.
        val client = OkHttpClient.Builder()
            .sslSocketFactory(clientCertificates.sslSocketFactory(), clientCertificates.trustManager)
            .dns(object : Dns {
                override fun lookup(hostname: String) = listOf(InetAddress.getByName(hostname))
            })
            .callTimeout(5, TimeUnit.SECONDS).build()
        repository = DefaultFoundationRepository(preferences, credentials, MeetSpaceApi(client))
        server.protocols = listOf(Protocol.HTTP_1_1)
        repeat(2) { server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST)) }
        enqueueVersion()
        assertEquals(FailureKind.NETWORK, failure { repository.addServer(origin) }.kind)
        assertEquals(2, server.requestCount)
        assertTrue(preferences.value.profiles.isEmpty())
    }

    @Test fun `cancelling the server check never starts a second request`() = runBlocking {
        server.enqueue(json(VERSION).setHeadersDelay(2, TimeUnit.SECONDS))
        enqueueVersion()
        val probe = async { repository.addServer(origin) }
        withContext(Dispatchers.IO) { assertEquals("/version", take().path) }
        withTimeout(1_000) { probe.cancelAndJoin() }
        assertEquals(1, server.requestCount)
        assertTrue(preferences.value.profiles.isEmpty())
    }

    @Test fun `losing the QR start response does not create another session`() = runBlocking {
        server.protocols = listOf(Protocol.HTTP_1_1)
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST))
        server.enqueue(json("{}", 201))
        val result = SecureTransport(api, origin, "").exchange(qrStartRequest(origin, ""))
        assertEquals(JsonPrimitive(0), result["status"])
        assertEquals("/api/v1/auth/qr/start", take().path)
        assertEquals(1, server.requestCount)
    }

    @Test fun `unknown commit permits basic auth and remains visible`() = runBlocking {
        server.enqueue(json("""{"version":"future-1","commit":"${"a".repeat(40)}","buildTime":"unknown"}"""))
        repository.addServer(origin)
        enqueueLogin("first-access", "first-cookie"); enqueueMe(); enqueueCapabilities()
        repository.login("test@example.com", "synthetic-password")
        assertEquals("future-1", repository.state.value.version!!.version)
        assertNotNull(repository.state.value.session)
    }

    @Test fun `wrong JSON schema and HTML never create a server profile`() = runBlocking {
        server.enqueue(json("{\"version\":\"1\"}"))
        assertEquals(FailureKind.INVALID_RESPONSE, failure { repository.addServer(origin) }.kind)
        assertTrue(repository.state.value.profiles.isEmpty())
        server.enqueue(MockResponse().setHeader("Content-Type", "text/html").setBody("<html>proxy</html>"))
        assertEquals(FailureKind.INVALID_RESPONSE, failure { repository.addServer(origin) }.kind)
        assertTrue(preferences.value.profiles.isEmpty())
    }

    @Test fun `login cannot send credentials until selected server version is verified`() = runBlocking {
        preferences.value = PersistedSettings(listOf(ServerProfile("saved-profile", origin)), "saved-profile")
        server.enqueue(json("{\"message\":\"unavailable\"}", 503))
        val error = failure { repository.login("test@example.com", "synthetic-password") }
        assertEquals(FailureKind.UNAVAILABLE, error.kind)
        assertNull(repository.state.value.version)
        assertNull(repository.state.value.session)
        assertEquals(1, server.requestCount)
        val request = take()
        assertEquals("/version", request.path)
        assertNull(request.getHeader("Authorization")); assertNull(request.getHeader("Cookie"))
        assertEquals(0L, request.bodySize)
    }

    @Test fun `login without a secure persistent cookie remains explicitly nonpersistent`() = runBlocking {
        enqueueVersion(); repository.addServer(origin)
        server.enqueue(json(loginBody("legacy-access")))
        enqueueMe(); enqueueCapabilities()
        repository.login("test@example.com", "synthetic-password")
        assertFalse(repository.state.value.session!!.supportsPersistentSession)
        assertTrue(credentials.values.isEmpty())
    }

    @Test fun `logout confirms server revocation and always removes local credential`() = runBlocking {
        connectAndLogin()
        server.enqueue(json("{\"status\":\"success\"}")
            .addHeader("Set-Cookie", "$SESSION_COOKIE=; Path=$AUTH_PATH; Secure; HttpOnly; Max-Age=0"))
        assertTrue(repository.logout().remoteConfirmed)
        assertNull(repository.state.value.session)
        assertTrue(credentials.values.isEmpty())
        assertNull(preferences.value.profiles.single().accountId)
        repeat(4) { take() }
        val logout = take()
        assertEquals("$AUTH_PATH/logout", logout.path)
        assertEquals("$SESSION_COOKIE=first-cookie", logout.getHeader("Cookie"))
        assertEquals("Bearer first-access", logout.getHeader("Authorization"))
    }

    @Test fun `failed remote logout returns unconfirmed and still erases local session`() = runBlocking {
        connectAndLogin()
        server.enqueue(json("{\"message\":\"unavailable\"}", 503))
        assertFalse(repository.logout().remoteConfirmed)
        assertNull(repository.state.value.session)
        assertTrue(credentials.values.isEmpty())
        assertNull(preferences.value.profiles.single().accountId)
    }

    @Test fun `logout can revoke a credential after restart before restoring the session`() = runBlocking {
        connectAndLogin()
        repeat(4) { take() }
        val restarted = newRepository()
        server.enqueue(json("""{"status":"success"}"""))
        assertTrue(restarted.logout().remoteConfirmed)
        val logoutRequest = take()
        assertEquals("$AUTH_PATH/logout", logoutRequest.path)
        assertTrue(logoutRequest.getHeader("Cookie") != null)
        assertNull(logoutRequest.getHeader("Authorization"))
        assertTrue(credentials.values.isEmpty())
        assertNull(preferences.value.profiles.single().accountId)
    }

    @Test fun `logout stores a durable marker even when deleting ciphertext fails`() = runBlocking {
        connectAndLogin()
        credentials.failDelete = true
        server.enqueue(json("{\"status\":\"success\"}"))
        assertEquals(FailureKind.STORAGE, failure { repository.logout() }.kind)
        assertNull(repository.state.value.session)
        assertNull(preferences.value.profiles.single().accountId)
        assertTrue(credentials.values.isNotEmpty())
        val restarted = newRepository()
        enqueueVersion()
        restarted.restore()
        assertNull(restarted.state.value.session)
        // The surviving ciphertext is unreachable and is never used for refresh.
        assertEquals(6, server.requestCount)
    }

    @Test fun `logout erases ciphertext even when persisting its marker fails`() = runBlocking {
        connectAndLogin()
        preferences.failWrite = true
        server.enqueue(json("{\"status\":\"success\"}"))
        assertEquals(FailureKind.STORAGE, failure { repository.logout() }.kind)
        assertNull(repository.state.value.session)
        assertNull(repository.state.value.selectedProfile!!.accountId)
        assertTrue(credentials.values.isEmpty())
        val restarted = newRepository()
        enqueueVersion(); restarted.restore()
        assertNull(restarted.state.value.session)
        assertEquals(6, server.requestCount)
    }

    @Test fun `failed switch or remove cannot expose a session after memory is cleared`() = runBlocking {
        connectAndLogin()
        preferences.failWrite = true
        assertEquals(FailureKind.STORAGE, failure { repository.selectServer(repository.state.value.selectedProfileId!!) }.kind)
        assertNull(repository.state.value.session)
        preferences.failWrite = false
        enqueueVersion(); enqueueLogin("restored-access", "first-cookie"); enqueueMe(); enqueueCapabilities()
        repository.restore()
        assertNotNull(repository.state.value.session)
        credentials.failDelete = true
        assertEquals(FailureKind.STORAGE, failure { repository.removeServer(repository.state.value.selectedProfileId!!) }.kind)
        assertNull(repository.state.value.session)
    }

    @Test fun `revoked saved session is deleted and is never retried automatically`() = runBlocking {
        connectAndLogin()
        val restarted = newRepository()
        enqueueVersion(); server.enqueue(json("{}", 401))
        assertEquals(FailureKind.SESSION_EXPIRED, failure { restarted.restore() }.kind)
        assertTrue(credentials.values.isEmpty())
        assertNull(restarted.state.value.session)
        assertEquals(6, server.requestCount)
    }

    @Test fun `restore rejects a credential refreshed as another account`() = runBlocking {
        connectAndLogin()
        val restarted = newRepository()
        enqueueVersion(); enqueueLogin("wrong-access", "wrong-cookie", "user-b")
        assertEquals(FailureKind.INVALID_RESPONSE, failure { restarted.restore() }.kind)
        assertTrue(credentials.values.isEmpty())
        assertNull(restarted.state.value.session)
    }

    @Test fun `rotated refresh cookie survives a later discovery failure`() = runBlocking {
        connectAndLogin()
        val restarted = newRepository()
        enqueueVersion(); enqueueLogin("renewed-access", "rotated-cookie")
        enqueueMe(); server.enqueue(json("{}", 503))
        assertEquals(FailureKind.UNAVAILABLE, failure { restarted.restore() }.kind)
        assertNull(restarted.state.value.session)
        assertEquals("rotated-cookie", credentials.values.values.single().value)
    }

    @Test fun `switching origins never sends old cookie or bearer to the new server`() = runBlocking {
        connectAndLogin()
        repeat(4) { take() }
        // Different port is a different origin even with the same hostname and trusted certificate.
        val second = MockWebServer()
        val cert = HeldCertificate.Builder().addSubjectAlternativeName("localhost").build()
        val serverCerts = HandshakeCertificates.Builder().heldCertificate(cert).build()
        val clientCerts = HandshakeCertificates.Builder().addTrustedCertificate(cert.certificate).build()
        second.useHttps(serverCerts.sslSocketFactory(), false); second.start()
        try {
            val secondOrigin = second.url("/").toString().removeSuffix("/")
            val allTrustedApi = MeetSpaceApi(OkHttpClient.Builder()
                .sslSocketFactory(clientCerts.sslSocketFactory(), clientCerts.trustManager).build())
            val fresh = DefaultFoundationRepository(preferences, credentials, allTrustedApi)
            second.enqueue(json(VERSION))
            fresh.addServer(secondOrigin)
            assertNull(fresh.state.value.session)
            val request = second.takeRequest(5, TimeUnit.SECONDS)!!
            assertNull(request.getHeader("Authorization")); assertNull(request.getHeader("Cookie"))
            assertEquals("first-cookie", credentials.values[SessionScope(origin, "user-a")]!!.value)
            assertEquals(2, fresh.state.value.profiles.size)
        } finally { second.shutdown() }
    }

    @Test fun `another account login starts empty and replaces only its scoped local credential`() = runBlocking {
        connectAndLogin()
        repeat(4) { take() }
        enqueueLogin("second-access", "second-cookie", "user-b")
        server.enqueue(json(ME.replace("user-a", "user-b")))
        enqueueCapabilities()
        repository.login("other@example.com", "synthetic-password")
        val login = take()
        assertNull(login.getHeader("Cookie")); assertNull(login.getHeader("Authorization"))
        assertEquals("user-b", repository.state.value.session!!.user.id)
        assertNull(credentials.values[SessionScope(origin, "user-a")])
        assertEquals("second-cookie", credentials.values[SessionScope(origin, "user-b")]!!.value)
        assertEquals("Bearer second-access", take().getHeader("Authorization"))
    }

    @Test fun `same server accounts keep isolated sessions and deletion switches to the next saved account`() = runBlocking {
        enqueueVersion()
        val first = repository.addServer(origin)
        enqueueLogin("first-access", "first-cookie"); enqueueMe(); enqueueCapabilities()
        repository.login("test@example.com", "synthetic-password")
        repeat(4) { take() }

        enqueueVersion()
        server.enqueue(json(loginBody("second-access", "user-b").replace("test@example.com", "other@example.com"))
            .addHeader("Set-Cookie", "$SESSION_COOKIE=second-cookie; Path=$AUTH_PATH; Secure; HttpOnly; Max-Age=3600"))
        server.enqueue(json(ME.replace("user-a", "user-b").replace("test@example.com", "other@example.com")))
        enqueueCapabilities()
        repository.addAccount(origin, "other@example.com", "another-password")
        val second = repository.state.value.selectedProfile!!
        assertEquals(2, repository.state.value.profiles.size)
        assertEquals(first.origin, second.origin)
        assertEquals("/version", take().path)
        val secondLogin = take()
        assertEquals("$AUTH_PATH/login", secondLogin.path)
        assertNull(secondLogin.getHeader("Cookie")); assertNull(secondLogin.getHeader("Authorization"))
        take(); take()
        assertEquals("first-cookie", credentials.values[SessionScope(origin, "user-a")]!!.value)
        assertEquals("second-cookie", credentials.values[SessionScope(origin, "user-b")]!!.value)

        // A fresh process must accept multiple identities on the same origin.
        enqueueVersion(); enqueueLogin("restart-access", "restart-cookie", "user-b")
        server.enqueue(json(ME.replace("user-a", "user-b").replace("test@example.com", "other@example.com")))
        enqueueCapabilities()
        repository = newRepository()
        repository.restore()
        assertEquals(2, repository.state.value.profiles.size)
        assertEquals("user-b", repository.state.value.session!!.user.id)
        take()
        assertEquals("$SESSION_COOKIE=second-cookie", take().getHeader("Cookie"))
        take(); take()

        // Switching restores the first account using only its own stored cookie.
        enqueueVersion(); enqueueLogin("first-refresh", "first-rotated"); enqueueMe(); enqueueCapabilities()
        repository.selectServer(first.id)
        assertEquals("user-a", repository.state.value.session!!.user.id)
        assertEquals("/version", take().path)
        val firstRefresh = take()
        assertEquals("$AUTH_PATH/refresh", firstRefresh.path)
        assertEquals("$SESSION_COOKIE=first-cookie", firstRefresh.getHeader("Cookie"))
        take(); take()

        server.enqueue(json("""{"status":"success"}"""))
        enqueueVersion(); enqueueLogin("second-refresh", "second-rotated", "user-b")
        server.enqueue(json(ME.replace("user-a", "user-b").replace("test@example.com", "other@example.com")))
        enqueueCapabilities()
        repository.deleteAccount("synthetic-password")
        val deletion = take()
        assertEquals("DELETE", deletion.method)
        assertEquals("$AUTH_PATH/me", deletion.path)
        assertEquals("Bearer first-refresh", deletion.getHeader("Authorization"))
        assertEquals("$SESSION_COOKIE=first-rotated", deletion.getHeader("Cookie"))
        assertTrue(deletion.body.readUtf8().contains("\"password\":\"synthetic-password\""))
        assertEquals("/version", take().path)
        val nextRefresh = take()
        assertEquals("$AUTH_PATH/refresh", nextRefresh.path)
        assertEquals("$SESSION_COOKIE=restart-cookie", nextRefresh.getHeader("Cookie"))
        take(); take()
        assertEquals(listOf(second.id), repository.state.value.profiles.map { it.id })
        assertEquals("user-b", repository.state.value.session!!.user.id)
        assertNull(credentials.values[SessionScope(origin, "user-a")])
        assertEquals("second-rotated", credentials.values[SessionScope(origin, "user-b")]!!.value)
    }

    @Test fun `failed second login leaves the current account and persistent sessions intact`() = runBlocking {
        connectAndLogin(); repeat(4) { take() }
        val before = repository.state.value
        enqueueVersion(); server.enqueue(json("{}", 401))
        assertEquals(FailureKind.INVALID_CREDENTIALS, failure { repository.addAccount(origin, "other@example.com", "wrong-password") }.kind)
        assertEquals(before, repository.state.value)
        assertEquals(before.profiles, preferences.value.profiles)
        assertEquals("first-cookie", credentials.values[SessionScope(origin, "user-a")]!!.value)
        take()
        assertNull(take().getHeader("Cookie"))
    }

    @Test fun `adding existing identity replaces its profile without duplicating it and survives restart`() = runBlocking {
        connectAndLogin(); repeat(4) { take() }
        enqueueVersion(); enqueueLogin("second-access", "second-cookie"); enqueueMe(); enqueueCapabilities()
        repository.addAccount(origin, "test@example.com", "synthetic-password")
        repeat(4) { take() }
        assertEquals(1, repository.state.value.profiles.size)
        enqueueVersion(); enqueueLogin("restored-access", "restored-cookie"); enqueueMe(); enqueueCapabilities()
        val restarted = newRepository()
        restarted.restore()
        assertEquals(repository.state.value.profiles, restarted.state.value.profiles)
        assertEquals("user-a", restarted.state.value.session!!.user.id)
        take()
        assertEquals("$SESSION_COOKIE=second-cookie", take().getHeader("Cookie"))
    }

    @Test fun `server conflict keeps the account and never reports deletion as successful`() = runBlocking {
        connectAndLogin(); repeat(4) { take() }
        server.enqueue(json("{}", 409))
        assertEquals(FailureKind.CONFLICT, failure { repository.deleteAccount("synthetic-password") }.kind)
        assertNotNull(repository.state.value.session)
        assertNotNull(credentials.values[SessionScope(origin, "user-a")])
    }

    @Test fun `deleting last account clears the selected profile and credentials`() = runBlocking {
        connectAndLogin(); repeat(4) { take() }
        server.enqueue(json("""{"status":"success"}"""))
        repository.deleteAccount("synthetic-password")
        assertNull(repository.state.value.session)
        assertNull(repository.state.value.selectedProfileId)
        assertTrue(preferences.value.profiles.isEmpty())
        assertTrue(credentials.values.isEmpty())
    }

    @Test fun `expired token refreshes without replaying account deletion`() = runBlocking {
        connectAndLogin(); repeat(4) { take() }
        server.enqueue(json("{}", 401)); enqueueLogin("fresh-token", "fresh-cookie")
        assertEquals(FailureKind.CONFLICT, failure { repository.deleteAccount("synthetic-password") }.kind)
        assertEquals("DELETE", take().method)
        assertEquals("$AUTH_PATH/refresh", take().path)
        assertEquals(6, server.requestCount)
        assertNotNull(repository.state.value.session)
        server.enqueue(json("""{"status":"success"}"""))
        repository.deleteAccount("synthetic-password")
        assertEquals("Bearer fresh-token", take().getHeader("Authorization"))
        assertTrue(repository.state.value.profiles.isEmpty())
    }

    @Test fun `confirmed deletion stays removed from memory even when settings write fails`() = runBlocking {
        connectAndLogin(); repeat(4) { take() }
        server.enqueue(json("""{"status":"success"}"""))
        preferences.failWrite = true
        assertEquals(FailureKind.STORAGE, failure { repository.deleteAccount("synthetic-password") }.kind)
        assertNull(repository.state.value.session)
        assertNull(repository.state.value.selectedProfile)
        assertTrue(credentials.values.isEmpty())
    }

    @Test fun `failed account persistence rolls credentials back and preserves current workspace`() = runBlocking {
        connectAndLogin(); repeat(4) { take() }
        val before = repository.state.value
        enqueueVersion(); enqueueLogin("other-token", "other-cookie", "user-b")
        server.enqueue(json(ME.replace("user-a", "user-b"))); enqueueCapabilities()
        preferences.failWrite = true
        assertEquals(FailureKind.STORAGE, failure { repository.addAccount(origin, "other@example.com", "synthetic-password") }.kind)
        assertEquals(before, repository.state.value)
        assertEquals(setOf(SessionScope(origin, "user-a")), credentials.values.keys)
        assertEquals("first-cookie", credentials.values.values.single().value)
    }

    @Test fun `wrong password does not remove account or local credentials`() = runBlocking {
        connectAndLogin()
        repeat(4) { take() }
        server.enqueue(json("{}", 422))
        val failure = failure { repository.deleteAccount("wrong-password") }
        assertEquals(FailureKind.INVALID_CREDENTIALS, failure.kind)
        assertTrue(failure.message.contains("неверный пароль", ignoreCase = true))
        assertEquals("user-a", repository.state.value.selectedProfile?.accountId)
        assertNotNull(repository.state.value.session)
        assertNotNull(credentials.values[SessionScope(origin, "user-a")])
        val request = take()
        assertEquals("DELETE", request.method)
        assertEquals("$AUTH_PATH/me", request.path)
    }

    @Test fun `redirects cannot forward login credentials to another origin`() = runBlocking {
        enqueueVersion(); repository.addServer(origin)
        val destination = MockWebServer().apply { start() }
        try {
            server.enqueue(MockResponse().setResponseCode(307).addHeader("Location", destination.url("/capture")))
            failure { repository.login("test@example.com", "synthetic-password") }
            assertEquals(0, destination.requestCount)
            assertNull(repository.state.value.session)
        } finally { destination.shutdown() }
    }

    @Test fun `production trust refuses a self signed certificate`() = runBlocking {
        val defaultTrust = DefaultFoundationRepository(preferences, credentials, MeetSpaceApi())
        server.enqueue(json(VERSION))
        assertEquals(FailureKind.TLS, failure { defaultTrust.addServer(origin) }.kind)
        assertTrue(preferences.value.profiles.isEmpty())
    }

    @Test fun `theme and profile removal persist without credentials in settings`() = runBlocking {
        connectAndLogin()
        repository.setTheme(ThemeMode.DARK)
        assertEquals(ThemeMode.DARK, preferences.value.theme)
        repository.removeServer(repository.state.value.selectedProfileId!!)
        assertTrue(credentials.values.isEmpty())
        assertTrue(preferences.value.profiles.isEmpty())
        assertNull(repository.state.value.session)
        assertNull(repository.state.value.selectedProfileId)
    }

    @Test fun `serialized login and server switch cannot activate a stale account`() = runBlocking {
        enqueueVersion(); val first = repository.addServer(origin)
        val second = MockWebServer().apply {
            useHttps(serverCertificates.sslSocketFactory(), false); start()
        }
        try {
            val secondOrigin = second.url("/").toString().removeSuffix("/")
            second.enqueue(json(VERSION))
            val secondProfile = repository.addServer(secondOrigin)
            enqueueVersion(); repository.selectServer(first.id)
            enqueueLogin("first-access", "first-cookie")
            server.enqueue(json(ME).setBodyDelay(200, TimeUnit.MILLISECONDS))
            enqueueCapabilities()
            second.enqueue(json(VERSION))
            val login = async { repository.login("test@example.com", "synthetic-password") }
            val select = async { repository.selectServer(secondProfile.id) }
            login.await(); select.await()
            assertEquals(secondProfile.id, repository.state.value.selectedProfileId)
            assertNull(repository.state.value.session)
            assertEquals("first-cookie", credentials.values[SessionScope(origin, "user-a")]!!.value)
            repeat(2) {
                val request = second.takeRequest(5, TimeUnit.SECONDS)!!
                assertNull(request.getHeader("Authorization")); assertNull(request.getHeader("Cookie"))
            }
        } finally { second.shutdown() }
    }

    @Test fun `cancellation during a slow response body releases repository mutex promptly`() = runBlocking {
        enqueueVersion(); repository.addServer(origin); take()
        enqueueLogin("first-access", "first-cookie")
        server.enqueue(json(ME).setBodyDelay(3, TimeUnit.SECONDS))
        val login = async { repository.login("test@example.com", "synthetic-password") }
        withContext(Dispatchers.IO) {
            assertEquals("$AUTH_PATH/login", take().path)
            assertEquals("$AUTH_PATH/me", take().path)
        }
        withTimeout(2_000) {
            login.cancelAndJoin()
            repository.setTheme(ThemeMode.LIGHT)
        }
        assertTrue(login.isCancelled)
        assertNull(repository.state.value.session)
        assertTrue(credentials.values.isEmpty())
    }

    @Test fun `concurrent reads share one refresh and use the rotated token`() = runBlocking {
        connectAndLogin()
        repeat(4) { take() }
        server.enqueue(json("{}", 401))
        enqueueLogin("rotated-access", "rotated-cookie")
        repeat(8) { server.enqueue(json("""{"status":"success","items":[]}""")) }
        val reads = List(8) { async(start = CoroutineStart.UNDISPATCHED) { repository.folders() } }
        reads.forEach { assertTrue(it.await().isEmpty()) }
        assertEquals("Bearer first-access", take().getHeader("Authorization"))
        assertEquals("$AUTH_PATH/refresh", take().path)
        repeat(8) { assertEquals("Bearer rotated-access", take().getHeader("Authorization")) }
        assertEquals(14, server.requestCount)
    }

    @Test fun `cancellation after refresh commits the rotated session without replaying the read`() = runBlocking {
        connectAndLogin()
        val writing = CompletableDeferred<Unit>()
        val resume = CompletableDeferred<Unit>()
        credentials.beforeWrite = { writing.complete(Unit); resume.await() }
        server.enqueue(json("{}", 401))
        enqueueLogin("rotated-access", "rotated-cookie")
        val read = async { repository.folders() }
        try {
            withTimeout(5_000) { writing.await() }
            read.cancel()
        } finally {
            resume.complete(Unit)
            read.cancelAndJoin()
        }
        assertTrue(read.isCancelled)
        assertEquals("rotated-cookie", credentials.values.values.single().value)
        assertEquals(6, server.requestCount)
        server.enqueue(json("{}", 403))
        assertEquals(FailureKind.FORBIDDEN, failure { repository.folders() }.kind)
        repeat(6) { take() }
        assertEquals("Bearer rotated-access", take().getHeader("Authorization"))
    }

    @Test fun `queued actions stay bound to the session that submitted them`() = runBlocking {
        connectAndLogin()
        enqueueLogin("next-access", "next-cookie", "user-b")
        server.enqueue(json(ME.replace("user-a", "user-b")))
        enqueueCapabilities()
        repeat(4) { server.enqueue(json("{}", 403)) }
        // Each call reaches the locked repository before the login can resume on this thread.
        val login = async(start = CoroutineStart.UNDISPATCHED) {
            repository.login("other@example.com", "synthetic-password")
        }
        val queued = listOf<suspend () -> Any?>(
            { repository.updateDisplayName("Previous account") },
            { repository.folders() },
            { repository.deleteAccount("synthetic-password") },
            { repository.logout() },
        ).map { action -> async(start = CoroutineStart.UNDISPATCHED) {
            try { action(); null } catch (failure: AppFailure) { failure.kind }
        } }
        login.await()
        val outcomes = queued.map { it.await() }
        assertEquals(7, server.requestCount)
        assertEquals(List(4) { FailureKind.CONFLICT }, outcomes)
        assertEquals("user-b", repository.state.value.session?.user?.id)
    }

    @Test fun `a request from the previous login is stale even for the same account`() = runBlocking {
        connectAndLogin()
        val writing = CompletableDeferred<Unit>()
        val resume = CompletableDeferred<Unit>()
        credentials.beforeWrite = {
            writing.complete(Unit)
            resume.await()
        }
        enqueueLogin("next-access", "next-cookie"); enqueueMe(); enqueueCapabilities()
        server.enqueue(json("{}", 403))
        val login = async {
            repository.login("test@example.com", "synthetic-password")
        }
        val queued = try {
            withTimeout(5_000) { writing.await() }
            // Capture the previous identity before the new credentials are committed.
            async(start = CoroutineStart.UNDISPATCHED) {
                failure { repository.updateDisplayName("Old draft") }
            }
        } finally {
            resume.complete(Unit)
        }
        login.await()
        assertEquals(FailureKind.CONFLICT, queued.await().kind)
        assertEquals(7, server.requestCount)
    }

    @Test fun `service unavailable with immediate retry cannot replay a profile change`() = runBlocking {
        connectAndLogin()
        server.enqueue(json("{}", 503).setHeader("Retry-After", "0"))
        server.enqueue(json("{}", 503))
        val result = failure { repository.updateDisplayName("New name") }
        assertEquals(FailureKind.UNAVAILABLE, result.kind)
        assertEquals(5, server.requestCount)
    }

    @Test fun `service unavailable cannot replay registration or a file upload`() = runBlocking {
        enqueueVersion(); repository.addServer(origin)
        repeat(4) { server.enqueue(json("{}", 503).setHeader("Retry-After", "0")) }
        val register = failure { repository.register("Test", "test@example.com", "synthetic-password") }
        assertEquals(FailureKind.UNAVAILABLE, register.kind)
        val upload = try {
            api.upload(origin, listOf("upload"), "synthetic", byteArrayOf(1))
            error("Expected rejection")
        } catch (failure: HttpFailure) { failure.statusCode }
        assertEquals(503, upload)
        assertEquals(3, server.requestCount)
    }

    @Test fun `too many requests is final and retains the session`() = runBlocking {
        connectAndLogin()
        server.enqueue(json("{}", 429).setHeader("Retry-After", "0"))
        assertEquals(FailureKind.RATE_LIMITED, failure { repository.folders() }.kind)
        assertEquals(5, server.requestCount)
        assertNotNull(repository.state.value.session)
    }

    @Test fun `a call deadline is a timeout and does not consume the next response`() = runBlocking {
        val trust = clientCertificates
        val short = MeetSpaceApi(OkHttpClient.Builder().sslSocketFactory(trust.sslSocketFactory(), trust.trustManager)
            .callTimeout(500, TimeUnit.MILLISECONDS).build())
        repository = DefaultFoundationRepository(preferences, credentials, short)
        server.enqueue(json(VERSION).setHeadersDelay(2, TimeUnit.SECONDS))
        enqueueVersion()
        val result = failure { repository.addServer(origin) }
        assertEquals(FailureKind.TIMEOUT, result.kind)
        repository = newRepository()
        assertEquals(origin, repository.addServer(origin).origin)
        assertEquals(2, server.requestCount)
    }

    @Test fun `malformed signaling ticket is a final contract error`() = runBlocking {
        connectAndLogin()
        server.enqueue(json("{}"))
        server.enqueue(json("{"))
        val result = failure { repository.openCall("00000000-0000-4000-8000-000000000001") }
        assertEquals(FailureKind.INVALID_RESPONSE, result.kind)
        assertEquals(6, server.requestCount)
    }

    private fun newRepository() = DefaultFoundationRepository(preferences, credentials, api)
    private suspend fun connectAndLogin(bio: String? = null) {
        enqueueVersion(); repository.addServer(origin)
        enqueueLogin("first-access", "first-cookie")
        server.enqueue(json(bio?.let { profileBody("Test", it) } ?: ME)); enqueueCapabilities()
        repository.login("test@example.com", "synthetic-password")
    }
    private fun profileBody(name: String, bio: String) =
        """{"status":"success","user":{"id":"user-a","email":"test@example.com","displayName":${JsonPrimitive(name)},"isAdmin":false,"bio":${JsonPrimitive(bio)}}}"""
    private fun qrStartRequest(origin: String, userId: String) = buildJsonObject {
        put("origin", origin)
        put("userId", userId)
        put("public", true)
        put("method", "POST")
        put("path", "/auth/qr/start")
    }
    private fun enqueueVersion() { server.enqueue(json(VERSION)) }
    private fun enqueueMe() { server.enqueue(json(ME)) }
    private fun enqueueCapabilities() { server.enqueue(json(CAPABILITIES)) }
    private fun enqueueLogin(token: String, cookie: String, user: String = "user-a") {
        server.enqueue(json(loginBody(token, user))
            .addHeader("Set-Cookie", "$SESSION_COOKIE=$cookie; Path=$AUTH_PATH; Secure; HttpOnly; Max-Age=3600"))
    }
    private fun take(): RecordedRequest = server.takeRequest(5, TimeUnit.SECONDS) ?: error("Missing request")
    private suspend fun failure(block: suspend () -> Any?): AppFailure = try {
        block(); error("Expected AppFailure")
    } catch (failure: AppFailure) { failure }
    private fun json(body: String, code: Int = 200) = MockResponse().setResponseCode(code)
        .setHeader("Content-Type", "application/json").setBody(body)
    private fun loginBody(token: String, id: String = "user-a") = """{"status":"success","accessToken":"$token","tokenType":"Bearer","expiresIn":3600,"user":{"id":"$id","email":"test@example.com","displayName":"Test"}}"""

    private companion object {
        const val VERSION = """{"version":"dev","commit":"unknown","buildTime":"unknown"}"""
        const val ME = """{"status":"success","user":{"id":"user-a","email":"test@example.com","displayName":"Test","isAdmin":false}}"""
        const val CAPABILITIES = """{"status":"success","buildVersion":"dev","capabilities":{"liveCaptions":false,"transcription":false,"aiSummary":false,"semanticSearch":false,"meetingAnalytics":false,"recordingModes":["composite"]}}"""
        const val CURRENT_CAPABILITIES = """{"status":"success","buildVersion":"20261030-eb18a39","capabilities":{"recordingModes":["composite","individual_tracks"]}}"""
    }
}

private class MemoryProfileStore : ProfileStore {
    var value = PersistedSettings()
    var failWrite = false
    override suspend fun read() = value
    override suspend fun write(settings: PersistedSettings) {
        if (failWrite) throw storageFailure()
        value = settings
    }
}

private class MemoryCredentialStore : CredentialStore {
    val values = mutableMapOf<SessionScope, StoredCredential>()
    var failDelete = false
    var beforeWrite: suspend () -> Unit = {}
    override suspend fun read(scope: SessionScope) = values[scope]
    override suspend fun write(scope: SessionScope, credential: StoredCredential) {
        beforeWrite()
        values[scope] = credential
    }
    override suspend fun delete(scope: SessionScope) {
        if (failDelete) throw storageFailure()
        values.remove(scope)
    }
}
