package com.meetspace.core.ssh

import android.content.Context
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.meetspace.core.model.*
import java.util.UUID
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.*

interface SshInstallerRepository {
    suspend fun plan(endpoint: SshEndpoint, credentials: SshCredentials, options: InstallOptions, expectedHostKey: SshHostKey? = null): InstallPlan
    suspend fun apply(ticket: InstallTicket, credentials: SshCredentials, dockerConsent: Boolean, acmeConsent: Boolean, expectedHostKey: SshHostKey? = null, smtpPassword: ByteArray? = null, adminPassword: ByteArray? = null): InstallStatus
    suspend fun control(action: String, ticket: InstallTicket, credentials: SshCredentials, expectedHostKey: SshHostKey? = null): InstallStatus
    suspend fun pending(): InstallTicket?
    suspend fun remember(ticket: InstallTicket)
    suspend fun forget()
}
private val Context.installPreferences by preferencesDataStore(name = "meetspace_install_job")

object SshInstallerRepositoryFactory {
    fun create(context: Context): SshInstallerRepository = AndroidSshInstallerRepository(context.applicationContext)
}

internal class AndroidSshInstallerRepository(private val context: Context, private val testBundle: InstallerBundle? = null) : SshInstallerRepository {
    private val pins = AndroidHostPinStore(context)
    private val transport = JschSshTransport()
    private val bundle by lazy { testBundle ?: InstallerBundle(InstallerBundle.names.associateWith { name -> context.assets.open(name).use { it.readBytes() } }) }
    private val bundles by lazy {
        if (testBundle != null) InstallerBundles(bundle) else InstallerBundles(bundle, listOf(
            InstallerBundle(InstallerBundle.names.associateWith { name -> context.assets.open("0.6.23/$name").use { it.readBytes() } }),
            InstallerBundle(InstallerBundle.names.associateWith { name -> context.assets.open("0.6.22/$name").use { it.readBytes() } }),
            InstallerBundle(InstallerBundle.names.associateWith { name -> context.assets.open("0.6.1-build46/$name").use { it.readBytes() } }),
            InstallerBundle(InstallerBundle.names.associateWith { name -> context.assets.open("0.6.1-build45/$name").use { it.readBytes() } }),
            InstallerBundle(InstallerBundle.names.associateWith { name -> context.assets.open("0.6.0-build43/$name").use { it.readBytes() } }),
            InstallerBundle(InstallerBundle.names.associateWith { name -> context.assets.open("0.5.2/$name").use { it.readBytes() } })
        ))
    }
    private val storageKey = stringPreferencesKey("public_ticket_v1")

    private suspend fun request(endpoint: SshEndpoint, credentials: SshCredentials, action: String, data: JsonObject, expectedHostKey: SshHostKey?, executionBundle: InstallerBundle = bundle): JsonObject =
        boundedInstallerRequest(timeoutMillis = if (action == "plan") 180_000 else 60_000) {
            val valid = SshInputValidator.validate(endpoint.host, endpoint.port.toString(), endpoint.user, "example.com").endpoint
            require(valid == endpoint)
            val pin = pins.read(endpoint) ?: throw SshFailure(SshFailureKind.UNTRUSTED_HOST, "Сначала подтвердите ключ SSH-сервера.")
            requireInstallerHostKey(pin, expectedHostKey)
            val payload = executionBundle.payload(action, data)
            try {
                currentCoroutineContext().ensureActive()
                parseInstallerReply(transport.executeInstaller(endpoint, credentials, pin, payload))
            } finally { payload.fill(0) }
        }

    override suspend fun plan(endpoint: SshEndpoint, credentials: SshCredentials, options: InstallOptions, expectedHostKey: SshHostKey?): InstallPlan = installerOperation(credentials) {
        val result = request(endpoint, credentials, "plan", installerPlanRequest(options), expectedHostKey)
        bundles.parseRequestedPlan(result, options.domain)
    }

    override suspend fun apply(ticket: InstallTicket, credentials: SshCredentials, dockerConsent: Boolean, acmeConsent: Boolean, expectedHostKey: SshHostKey?, smtpPassword: ByteArray?, adminPassword: ByteArray?): InstallStatus = installerOperation(credentials, smtpPassword, adminPassword) {
        if (ticket.plan.options.smtp != null) require(smtpPassword != null && smtpPassword.isNotEmpty() && smtpPassword.size <= 4096 && smtpPassword.none { it == 0.toByte() || it == 10.toByte() || it == 13.toByte() })
        if (ticket.plan.options.admin != null) {
            requireNotNull(adminPassword)
            val decoded = adminPassword.toString(Charsets.UTF_8)
            val encoded = decoded.toByteArray(Charsets.UTF_8)
            try { require(isValidInstallAdminPassword(decoded) && adminPassword.contentEquals(encoded)) }
            finally { encoded.fill(0) }
        }
        parseInstallStatus(request(ticket.endpoint, credentials, "apply", buildJsonObject {
            put("plan", jsonObject(ticket.plan.json)); put("jobId", ticket.jobId); put("confirmedPlanHash", ticket.plan.hash)
            put("confirmDockerInstall", dockerConsent); put("acceptAcmeTerms", acmeConsent)
            if (ticket.plan.options.smtp != null) put("smtpPassword", requireNotNull(smtpPassword).toString(Charsets.UTF_8))
            if (ticket.plan.options.admin != null) put("adminPassword", requireNotNull(adminPassword).toString(Charsets.UTF_8))
        }, expectedHostKey, bundles.forPlan(jsonObject(ticket.plan.json), allowHistorical = true)), ticket)
    }

    override suspend fun control(action: String, ticket: InstallTicket, credentials: SshCredentials, expectedHostKey: SshHostKey?): InstallStatus = installerOperation(credentials) {
        require(action in setOf("status", "cancel", "resume"))
        parseInstallStatus(request(ticket.endpoint, credentials, action, buildJsonObject {
            put("jobId", ticket.jobId); put("planHash", ticket.planHash)
            if (action == "resume") put("confirmedPlanHash", ticket.planHash)
        }, expectedHostKey, bundles.forPlan(jsonObject(ticket.plan.json), allowHistorical = true)), ticket)
    }

    override suspend fun remember(ticket: InstallTicket): Unit = withContext(Dispatchers.IO) {
        require(UUID.fromString(ticket.jobId).toString() == ticket.jobId)
        val raw = buildJsonObject {
            put("host", ticket.endpoint.host); put("port", ticket.endpoint.port); put("user", ticket.endpoint.user)
            put("plan", jsonObject(ticket.plan.json)); put("jobId", ticket.jobId)
        }.toString()
        context.installPreferences.edit { it[storageKey] = raw }
    }

    override suspend fun pending(): InstallTicket? = withContext(Dispatchers.IO) {
        val raw = context.installPreferences.data.first()[storageKey] ?: return@withContext null
        val data = jsonObject(raw)
        val endpoint = SshInputValidator.validate(data.string("host"), data.string("port"), data.string("user"), "example.com").endpoint
        InstallTicket(endpoint, bundles.parse(data.getValue("plan").jsonObject, allowHistorical = true), data.string("jobId"))
    }
    override suspend fun forget() { context.installPreferences.edit { it.remove(storageKey) } }
}

/** Include lazy asset reads, signature checks and JSON processing in the worker context.
 * Keep cleanup outside the dispatch boundary, including cancellation before the worker starts. */
internal suspend fun <T> installerOperation(
    credentials: SshCredentials,
    smtpPassword: ByteArray? = null,
    adminPassword: ByteArray? = null,
    block: suspend () -> T,
): T = try {
    withContext(Dispatchers.IO) { block() }
} finally {
    smtpPassword?.fill(0)
    adminPassword?.fill(0)
    credentials.destroy()
}

/** Fresh plans always resolve the latest release; saved plans keep their frozen version on apply/resume. */
internal fun installerPlanRequest(options: InstallOptions): JsonObject = buildJsonObject {
    put("options", buildJsonObject {
        put("domain", SshInputValidator.normalizeDomain(options.domain))
        put("publicIpv4", options.publicIpv4.trim())
        put("acmeEmail", options.acmeEmail.trim())
        put("imageMode", options.imageMode.wire)
        put("allowSharedNginx", true)
        put("allowAlternateHttps", true)
        if (options.imageMode == InstallImageMode.IMAGES) put("imageRelease", "latest")
        options.admin?.let { admin ->
            require(admin.isValid())
            put("admin", buildJsonObject { put("username", admin.username); put("httpsPort", admin.httpsPort) })
        }
        options.smtp?.let { smtp ->
            require(smtp.isValid())
            put("smtp", buildJsonObject {
                put("host", smtp.host); put("port", smtp.port); put("from", smtp.from)
                put("username", smtp.username); put("tlsMode", smtp.tlsMode)
            })
        }
    })
}

/** Compare before opening an authenticated connection; JSch also pins the actual handshake. */
internal fun requireInstallerHostKey(pin: SshHostKey, expected: SshHostKey?) {
    if (expected != null && pin != expected) {
        throw SshFailure(SshFailureKind.HOST_KEY_CHANGED, "Ключ SSH-сервера изменился после проверки. Повторите проверку сервера.")
    }
}

/** An operation deadline is a recoverable network failure; caller cancellation remains cancellation. */
internal suspend fun <T> boundedInstallerRequest(timeoutMillis: Long = 60_000, block: suspend () -> T): T = try {
    withTimeout(timeoutMillis) { block() }
} catch (_: TimeoutCancellationException) {
    currentCoroutineContext().ensureActive()
    throw SshFailure(SshFailureKind.TIMEOUT, "SSH-сервер не ответил вовремя. Состояние задания неизвестно; подключитесь снова.")
}
