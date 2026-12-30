package com.meetspace.core.data

import android.annotation.SuppressLint
import android.content.Context
import com.meetspace.core.model.*
import android.os.Handler
import android.os.Looper
import android.webkit.*
import java.util.Base64
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.*
import kotlinx.serialization.json.*

/**
 * Isolated, invisible HTTPS context for the bundled MLS implementation. Never loads the selected
 * server, third-party scripts or a network resource. IndexedDB is partitioned by a synthetic
 * per-server origin and by account in the vault. Calls are serialized by the session repository.
 */
internal class AndroidSecureEngine(private val app: Context) : SecureEngine {
    private val main = Handler(Looper.getMainLooper())
    private var current: Page? = null
    private val source by lazy {
        app.assets.open("meetspace-e2ee.js").use { it.readBytes().decodeToString() }
    }

    private val pins by lazy { app.getSharedPreferences("e2ee-chat-pins", Context.MODE_PRIVATE) }
    override fun protected(scope: SessionScope, id: String, enabled: Boolean): Boolean {
        val key = MessagingApi.sha256("${scope.origin}/${scope.accountId}/$id".toByteArray())
        if (pins.getBoolean(key, false)) return true
        if (enabled && !pins.edit().putBoolean(key, true).commit()) {
            throw AppFailure(FailureKind.STORAGE, "Не удалось сохранить режим шифрования чата.")
        }
        return enabled
    }

    override fun reset() {
        val page = synchronized(this) { current.also { current = null } }
        if (page != null) main.post { page.close() }
    }

    override suspend fun call(origin: String, userId: String, op: String, args: JsonObject, http: EngineHttp): JsonObject {
        val page = try {
            val script = withContext(Dispatchers.IO) { source }
            withContext(Dispatchers.Main.immediate) {
                val previous = synchronized(this@AndroidSecureEngine) { current }
                if (previous?.scope == (origin to userId) && !previous.failed.get()) previous
                else {
                    previous?.close()
                    Page(origin to userId, script).also { synchronized(this@AndroidSecureEngine) { current = it } }
                }
            }
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { secureFailure() }
        val call = UUID.randomUUID().toString()
        val message = buildJsonObject {
            put("type", "call"); put("id", call); put("origin", origin); put("userId", userId)
            put("op", op); put("args", args)
        }
        return withTimeoutOrNull(300_000) {
            coroutineScope {
                if (withTimeoutOrNull(20_000) { page.ready.await() } != true) secureFailure()
                val pending = Command(call, this, http)
                page.active = pending
                try {
                    page.send(message)
                    pending.deferred.await()
                } finally {
                    page.active = null
                    if (!pending.deferred.isCompleted) {
                        pending.deferred.cancel()
                        withContext(NonCancellable) {
                            page.send(buildJsonObject { put("type", "cancel"); put("id", call) })
                        }
                    }
                }
            }
        } ?: throw AppFailure(FailureKind.TIMEOUT, "Истекло время операции шифрования. Повторите попытку.")
    }

    private class Command(val id: String, val scope: CoroutineScope, val http: EngineHttp) {
        val deferred = CompletableDeferred<JsonObject>()
    }

    @SuppressLint("SetJavaScriptEnabled")
    private inner class Page(val scope: Pair<String, String>, script: String) {
        val ready = CompletableDeferred<Boolean>()
        val failed = AtomicBoolean()
        @Volatile var active: Command? = null
        private val host = MessagingApi.sha256(scope.first.toByteArray()).chunked(32).joinToString(".")
        private val base = "https://$host.meetspace.invalid/"
        private val view = WebView(app)
        private var closed = false
        init {
            view.settings.apply {
                allowFileAccess = false; allowContentAccess = false
                mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
                cacheMode = WebSettings.LOAD_NO_CACHE
                domStorageEnabled = true; javaScriptEnabled = true
                javaScriptCanOpenWindowsAutomatically = false
            }
            view.webChromeClient = object : WebChromeClient() {
                override fun onConsoleMessage(consoleMessage: ConsoleMessage) = true
            }
            val html = """<!doctype html><meta charset="utf-8"><meta http-equiv="Content-Security-Policy" content="default-src 'none'; script-src 'none'; base-uri 'none'; form-action 'none'; frame-src 'none'">"""
            view.webViewClient = object : WebViewClient() {
                override fun onPageFinished(view: WebView, url: String) {
                    if (url == base && !closed && !ready.isCompleted) {
                        view.evaluateJavascript(script, null)
                    }
                }
                override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest) = true
                override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse {
                    if (request.isForMainFrame && request.method=="GET" && request.url.toString()==base)
                        return WebResourceResponse("text/html", "utf-8", html.byteInputStream())
                    return WebResourceResponse("text/plain", "utf-8", 403, "Blocked", emptyMap(), null)
                }
                override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
                    fail(); close(); return true
                }
            }
            view.addJavascriptInterface(Bridge { receive(it) }, "MeetSpaceNative")
            view.loadUrl(base)
        }
        suspend fun send(frame: JsonObject) {
            val encoded = withContext(Dispatchers.Default) { Base64.getEncoder().encodeToString(frame.toString().toByteArray()) }
            withContext(Dispatchers.Main.immediate) {
                if (!closed) {
                    // Only Base64 appears in source code. Bound each evaluation for large attachment frames.
                    if (encoded.length <= 128 * 1024) view.evaluateJavascript("MeetSpaceE2EE.receive('$encoded')", null)
                    else {
                        val key = "ms" + UUID.randomUUID().toString().replace("-", "")
                        view.evaluateJavascript("window.$key=[]", null)
                        for (part in encoded.chunked(128 * 1024)) view.evaluateJavascript("window.$key.push('$part')", null)
                        view.evaluateJavascript("MeetSpaceE2EE.receive(window.$key.join(''));delete window.$key", null)
                    }
                }
            }
        }
        fun receive(text: String) {
            try {
                if (text.length > 32 * 1024 * 1024) throw InvalidContract()
                val frame = wireJson.parseToJsonElement(text).jsonObject
                val type = frame.string("type")
                if (type == "ready") { ready.complete(true); return }
                val command = active ?: return
                val id = frame.string("id")
                when {
                    type == "result" && id == command.id -> {
                        if (frame.flag("ok")) command.deferred.complete(frame["value"]?.jsonObject ?: buildJsonObject {})
                        else {
                            val reason = (frame["error"] as? JsonPrimitive)?.contentOrNull
                                ?.takeIf { it.length in 1..220 && it.any { c -> c in 'А'..'я' } && it.none(Char::isISOControl) }
                                ?: "Не удалось выполнить операцию. Проверьте подключение и ключи шифрования."
                            command.deferred.completeExceptionally(AppFailure(FailureKind.CONFLICT, reason))
                        }
                    }
                    type == "http" && frame.string("callId") == command.id -> command.scope.launch(Dispatchers.IO) {
                        try {
                            val response = command.http(frame)
                            if (active === command) send(buildJsonObject {
                                put("type", "response"); put("id", id)
                                response.forEach { (key, value) -> put(key, value) }
                            })
                        } catch (e: CancellationException) { throw e }
                        catch (e: Exception) { command.deferred.completeExceptionally(e) }
                    }
                }
            } catch (_: Exception) { fail() }
        }
        fun fail() {
            failed.set(true)
            ready.complete(false)
            active?.deferred?.completeExceptionally(InvalidContract())
        }
        fun close() {
            if (closed) return
            closed = true; fail()
            view.removeJavascriptInterface("MeetSpaceNative")
            view.destroy()
        }
    }
    private class Bridge(private val receive: (String) -> Unit) {
        @JavascriptInterface fun postMessage(message: String) = receive(message)
    }
}
