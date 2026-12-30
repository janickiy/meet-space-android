package com.meetspace.core.data

import com.meetspace.core.model.AppFailure
import com.meetspace.core.model.FailureKind
import kotlinx.serialization.json.*
import okhttp3.CookieJar

internal typealias EngineHttp = suspend (JsonObject) -> JsonObject
internal interface SecureEngine {
    suspend fun call(origin: String, userId: String, op: String, args: JsonObject, http: EngineHttp): JsonObject
    fun reset()
    fun protected(scope: SessionScope, id: String, enabled: Boolean): Boolean = enabled
}

internal fun secureFailure(): Nothing = throw AppFailure(FailureKind.INCOMPATIBLE_SERVER,
    "Не удалось запустить шифрование. Обновите Android System WebView и приложение MeetSpace.")
internal fun JsonObject.string(key: String) = (get(key) as? JsonPrimitive)?.takeIf { it.isString }?.content ?: throw InvalidContract()
internal fun JsonObject.flag(key: String) = (get(key) as? JsonPrimitive)?.takeUnless { it.isString }?.booleanOrNull == true

/** Per-operation credentials. Public QR endpoints cannot access an existing user's bearer token or cookies. */
internal class SecureTransport(private val api: MeetSpaceApi, private val origin: String, private val userId: String,
    private val token: String? = null, private val loginJar: SessionCookieJar? = null) {
    var login: LoginCredentials? = null
        private set
    suspend fun exchange(data: JsonObject): JsonObject {
        if (data.string("origin") != origin || data.string("userId") != userId) throw InvalidContract()
        val path = data.string("path")
        val method = data.string("method")
        val public = data.flag("public")
        val finish = path == "/auth/qr/finish"
        if (!allowedPath(path, method, public) || public != userId.isEmpty() ||
            !public && token.isNullOrBlank() || finish && (loginJar == null || login != null)) throw InvalidContract()
        val body = data["body"]?.takeUnless { it == JsonNull }?.jsonObject
        if (path.substringBefore('?').matches(messageMutation) && method in setOf("POST", "PATCH")) {
            if (body == null || body.string("text").isNotEmpty() || body.string("ciphertext").isBlank()) throw InvalidContract()
        }
        val (status, raw) = try {
            api.e2eeRequest(origin, path, method, body?.toString(), if (public) null else token,
                if (finish) loginJar!! else CookieJar.NO_COOKIES)
        } catch (failure: HttpFailure) {
            if (failure.statusCode == 401 && !public) throw failure
            failure.statusCode to "{}"
        } catch (_: java.io.IOException) { 0 to "{}" }
        if (finish && status == 200) login = api.loginResponse(raw)
        return buildJsonObject {
            put("status", status)
            put("body", wireJson.parseToJsonElement(raw).jsonObject)
        }
    }
    companion object {
        private val messageMutation = Regex("/conversations/[a-f0-9-]+/messages(?:/[a-f0-9-]+)?")
        private val privatePaths = Regex("/(?:e2ee/[-a-zA-Z0-9_/]+|conversations(?:/[-a-zA-Z0-9_/]+)?|auth/me|me)")
        internal fun allowedPath(path: String, method: String, public: Boolean): Boolean {
            if (path.length > 8192 || path.any { it.isWhitespace() || it.isISOControl() || it in "#\\" }) return false
            if (public) return method == "POST" && path in setOf("/auth/qr/start", "/auth/qr/preview", "/auth/qr/finish")
            if (path.startsWith("/auth/qr/")) return method == "POST" && path in setOf("/auth/qr/request", "/auth/qr/approve")
            val route = path.substringBefore('?')
            if (!privatePaths.matches(route) || "//" in route) return false
            return when {
                route.startsWith("/e2ee/") -> method in setOf("GET", "POST", "PUT", "DELETE")
                route.startsWith("/conversations/") && "/e2ee" in route -> method in setOf("GET", "POST", "PUT")
                messageMutation.matches(route) -> method in setOf("GET","POST","PATCH")
                else -> method == "GET"
            }
        }
    }
}
