package com.meetspace.core.ssh

import com.meetspace.core.model.*
import java.io.File
import java.security.KeyPairGenerator
import java.security.Signature
import java.util.Base64
import kotlinx.serialization.json.*
import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test

class InstallerProtocolTest {
    // External files are declared as signedInstallerBundle inputs in core/ssh/build.gradle.kts.
    private fun files() = InstallerBundle.names.associateWith { File("../../installer/v1/$it").readBytes() }
    private fun bundle() = InstallerBundle(files())
    /** Exercise signed policy variants without changing the shipped recipe or trust root. */
    private fun signedRecipeBundle(transform: (JsonObject) -> JsonObject): InstallerBundle {
        val files = files().toMutableMap()
        val key = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
        val manifest = transform(jsonObject(files.getValue("release.json").toString(Charsets.UTF_8)))
        files["release.json"] = manifest.toString().toByteArray()
        files["trust-root.pem"] = ("-----BEGIN PUBLIC KEY-----\n" + Base64.getEncoder().encodeToString(key.public.encoded) +
            "\n-----END PUBLIC KEY-----\n").toByteArray()
        files["release.sig"] = Signature.getInstance("SHA256withRSA").apply {
            initSign(key.private); update(files.getValue("release.json"))
        }.sign()
        return InstallerBundle(files)
    }
    private fun legacySourcePolicyBundle() = signedRecipeBundle {
        JsonObject(it + ("sourcePolicy" to JsonPrimitive("github-latest-stable-v1")))
    }
    private fun artifactRepositoryBundle() = signedRecipeBundle {
        JsonObject(it + ("prebuiltRepository" to JsonPrimitive("janickiy/meetspace_docker_built")))
    }
    private fun rehashPlan(value: JsonObject): JsonObject {
        val data = JsonObject(value.filterKeys { it != "hash" })
        return JsonObject(data + ("hash" to JsonPrimitive(sha256(canonicalJson(data).toByteArray()))))
    }
    private fun failed(code: String, action: () -> Unit) {
        try { action(); fail("Expected rejection") } catch (failure: InstallFailure) { assertEquals(code, failure.code) }
    }
    @Test fun signedBundleValidatesOnJvm() { assertEquals("source-v1", bundle().manifest.string("profile")) }
    @Test fun changedCodeFailsBeforeRemoteExecution() {
        val files = files().toMutableMap(); files["runner.py"] = files.getValue("runner.py") + 10.toByte()
        failed("RELEASE_INVALID") { InstallerBundle(files) }
    }
    @Test fun changedManifestSignatureRejected() {
        val files = files().toMutableMap(); files["release.json"] = files.getValue("release.json") + 32.toByte()
        failed("RELEASE_INVALID") { InstallerBundle(files) }
    }
    @Test fun userInputIsOnlyBase64DataInFixedBootstrap() {
        val attack = "'; __import__('os').system('touch /tmp/evil') #"
        val payload = bundle().payload("plan", buildJsonObject { put("domain", attack) }).toString(Charsets.UTF_8)
        assertFalse(payload.contains(attack)); assertTrue(payload.contains("compile(_b['runner.py']"))
        val encoded = payload.substringAfter("b64decode('").substringBefore("')")
        assertTrue(Base64.getDecoder().decode(encoded).toString(Charsets.UTF_8).contains(attack))
    }
    @Test fun arbitraryActionCannotReachShell() {
        assertThrows(IllegalArgumentException::class.java) { bundle().payload("delete", buildJsonObject { }) }
    }
    @Test fun errorsCannotRenderArbitraryRemoteOutput() {
        failed("INVALID_RESPONSE") { parseInstallerReply("""{"protocol":"MSI1","ok":false,"errorCode":"password=secret"}""") }
        failed("DISK_SPACE") { parseInstallerReply("""{"protocol":"MSI1","ok":false,"errorCode":"DISK_SPACE"}""") }
    }
    @Test fun wrongProtocolAndOversizedResponsesRejected() {
        failed("INVALID_RESPONSE") { parseInstallerReply("""{"protocol":"other","ok":true,"result":{}}""") }
        failed("RESPONSE_LIMIT") { parseInstallerReply("x".repeat(262145)) }
    }
    @Test fun planHashAndReleaseBindingChecked() {
        val bundle = bundle(); val plan = validPlan(bundle)
        assertEquals("example.com", bundle.parsePlan(plan).options.domain)
        failed("PLAN_INVALID") { bundle.parsePlan(JsonObject(plan + ("commit" to JsonPrimitive("0".repeat(40))))) }
        failed("PLAN_INVALID") { bundle.parsePlan(JsonObject(plan + ("hash" to JsonPrimitive("0".repeat(64))))) }
    }
    @Test fun installationOriginRequiresCanonicalDomainMatchingTheRequest() {
        val bundle = bundle()
        val registry = InstallerBundles(bundle)
        val plan = validPlan(bundle)
        assertEquals("https://example.com", registry.parseRequestedPlan(plan, "https://EXAMPLE.COM/").publicOrigin)
        failed("PLAN_INVALID") { registry.parseRequestedPlan(plan, "another.example.org") }
        for (domain in listOf("https://example.com", "example.com:8443", "example.com/path", "other@example.com")) {
            val options = JsonObject(plan.getValue("options").jsonObject + ("domain" to JsonPrimitive(domain)))
            failed("PLAN_INVALID") { bundle.parsePlan(rehashPlan(JsonObject(plan + ("options" to options)))) }
        }
    }

    private fun separatePlan(base: JsonObject, port: Int = 8443, httpMode: String = "direct",
        owner: String = "caddy", adminPort: Int? = 8081): JsonObject {
        val options = buildJsonObject {
            for ((key, value) in base.getValue("options").jsonObject) put(key, value)
            put("allowAlternateHttps", true); put("allowSharedNginx", true)
            if (adminPort != null) put("admin", buildJsonObject { put("username", "admin"); put("httpsPort", adminPort) })
        }
        val ingress = buildJsonObject {
            put("mode", "separate"); put("httpsPort", port); put("httpMode", httpMode); put("owner443", owner)
        }
        val ports = buildJsonObject { put("tcp", JsonArray(listOfNotNull(80, port, 3478, 5349, 50010, adminPort).map(::JsonPrimitive))) }
        return rehashPlan(JsonObject(base + mapOf("options" to options, "ingress" to ingress, "ports" to ports)))
    }

    @Test fun separateWebPortAndOwnerSurviveTicketRecoveryInBothImageModes() {
        val bundle = bundle()
        for (base in listOf(validPlan(bundle), prebuiltPlan(bundle))) {
            for (mode in listOf("direct", "nginx", "external")) {
                val plan = bundle.parsePlan(separatePlan(base, httpMode = mode, owner = "docker:gateway-1"))
                assertEquals("https://example.com:8443", plan.publicOrigin)
                assertEquals("https://example.com:8081", plan.options.admin?.url(plan.options.domain))
                assertEquals(8443, plan.httpsPort)
                assertEquals(mode, plan.httpMode)
                assertNull(plan.nginxProxyPort)
                assertEquals("Docker · gateway-1", plan.owner443)
                assertEquals(plan, bundle.parsePlan(jsonObject(plan.json)))
            }
        }
        val last = bundle.parsePlan(separatePlan(validPlan(bundle), port = 8542, owner = "", adminPort = null))
        assertEquals("https://example.com:8542", last.publicOrigin)
        assertEquals("служба не определена", last.owner443)
        val external = bundle.parsePlan(separatePlan(validPlan(bundle), port = 443, httpMode = "external", owner = ""))
        assertEquals("https://example.com", external.publicOrigin)
        assertNull(external.owner443)
    }

    @Test fun separateWebPortRejectsInconsistentOrUntrustedIngressEvenWithRecomputedHash() {
        val bundle = bundle()
        val base = validPlan(bundle)
        val plan = separatePlan(base)
        fun invalid(value: JsonObject) = failed("PLAN_INVALID") { bundle.parsePlan(rehashPlan(value)) }
        for (port in listOf(443, 8442, 8543, 50010)) invalid(separatePlan(base, port = port, owner = ""))
        invalid(separatePlan(base, port = 443, httpMode = "external"))
        invalid(separatePlan(base, adminPort = 8443))
        invalid(separatePlan(base, owner = "caddy\nprivate"))
        invalid(separatePlan(base, httpMode = "other"))
        val ingress = plan.getValue("ingress").jsonObject
        for ((key, value) in mapOf("mode" to JsonPrimitive("other"), "httpsPort" to JsonPrimitive("8443"),
            "owner443" to JsonNull, "loopbackPort" to JsonPrimitive(19080))) {
            invalid(JsonObject(plan + ("ingress" to JsonObject(ingress + (key to value)))))
        }
        val options = plan.getValue("options").jsonObject
        for (key in listOf("allowSharedNginx", "allowAlternateHttps")) {
            invalid(JsonObject(plan + ("options" to JsonObject(options - key))))
            invalid(JsonObject(plan + ("options" to JsonObject(options + (key to JsonPrimitive("true"))))))
        }
        invalid(JsonObject(plan - "ports"))
        invalid(JsonObject(plan + ("ports" to separatePlan(base, port = 8444).getValue("ports"))))
        invalid(JsonObject(plan + ("ports" to separatePlan(base, adminPort = null).getValue("ports"))))
    }
    @Test fun emailFreeAndLegacyPlansRetainTheirOriginalHashWhenReopened() {
        val bundle = bundle()
        for (email in listOf("", "owner@example.com")) {
            val original = validPlan(bundle, email)
            val parsed = bundle.parsePlan(original)
            assertEquals(email, parsed.options.acmeEmail)
            assertEquals(original.string("hash"), parsed.hash)
            assertEquals(parsed, bundle.parsePlan(jsonObject(parsed.json)))
        }
        assertEquals("", InstallOptions("example.com", "8.8.8.8").acmeEmail)
    }
    @Test fun smtpMetadataRejectsMalformedAddressesAndInsecureTransport() {
        val smtp=InstallSmtpOptions("smtp.example.com",465,"meet@example.com","smtp-user","tls")
        assertTrue(smtp.isValid());assertTrue(smtp.copy(port=587,tlsMode="starttls").isValid())
        for (invalid in listOf(smtp.copy(host="https://smtp.example.com"),smtp.copy(port=0),smtp.copy(tlsMode="none"),
            smtp.copy(from=".meet@example.com"),smtp.copy(from="meet@-example.com"),smtp.copy(username="user\r\n"))) assertFalse(invalid.isValid())
        assertTrue(isValidInstallSmtpPassword("test-only"));assertFalse(isValidInstallSmtpPassword(""))
        assertFalse(isValidInstallSmtpPassword("test\nonly"));assertFalse(isValidInstallSmtpPassword("я".repeat(2049)))
    }
    @Test fun smtpPlanPreservesPublicMetadataAndRejectsEmbeddedPasswords() {
        val bundle=bundle()
        val smtp=buildJsonObject { put("host","smtp.example.com");put("port",465);put("from","meet@example.com");put("username","smtp-user");put("tlsMode","tls") }
        fun withSmtp(value:JsonObject):JsonObject {
            val plan=validPlan(bundle)
            val options=JsonObject(plan.getValue("options").jsonObject+("smtp" to value))
            val data=JsonObject(plan.filterKeys { it!="hash" }+("options" to options))
            return JsonObject(data+("hash" to JsonPrimitive(sha256(canonicalJson(data).toByteArray()))))
        }
        val plan=bundle.parsePlan(withSmtp(smtp));assertEquals("smtp-user",plan.options.smtp?.username)
        assertEquals(plan,bundle.parsePlan(jsonObject(plan.json)))
        failed("PLAN_INVALID") { bundle.parsePlan(withSmtp(JsonObject(smtp+("password" to JsonPrimitive("never-save-this"))))) }
    }
    @Test fun adminParametersMatchBackendUnicodePasswordAndPortRules() {
        assertTrue(InstallAdminOptions().isValid())
        assertTrue(InstallAdminOptions("owner+admin@example.com", 9443).isValid())
        for (name in listOf("ab", "Admin", " bad", "../admin", "аdmin", "a".repeat(41))) assertFalse(InstallAdminOptions(name).isValid())
        for (port in listOf(0, 443, 1023, 8082, 3478, 5349, 50010, 49160, 49259, 65536)) assertFalse(InstallAdminOptions(httpsPort = port).isValid())
        for (password in listOf("abcdefgh", "длинныйпароль", "😀".repeat(8), "😀".repeat(128), "a".repeat(128))) assertTrue(isValidInstallAdminPassword(password))
        for (password in listOf("1234567", "😀".repeat(7), "a".repeat(129), "abcd\u0000efgh", "abcd\nefgh", "abcd\refgh", "abcdefgh\uD800")) assertFalse(isValidInstallAdminPassword(password))
        assertTrue(validImageRelease("0.6.1")); assertTrue(validImageRelease("v0.6.1-beta"))
    }
    @Test fun adminPlanRetainsOnlyPublicFieldsAcrossReopenAndRejectsPasswordSmuggling() {
        val bundle = bundle()
        val admin = buildJsonObject { put("username", "admin"); put("httpsPort", 9443) }
        fun withAdmin(value: JsonElement): JsonObject {
            val plan = validPlan(bundle)
            val options = JsonObject(plan.getValue("options").jsonObject + ("admin" to value))
            val data = JsonObject(plan.filterKeys { it != "hash" } + ("options" to options))
            return JsonObject(data + ("hash" to JsonPrimitive(sha256(canonicalJson(data).toByteArray()))))
        }
        val plan = bundle.parsePlan(withAdmin(admin))
        assertEquals(InstallAdminOptions("admin", 9443), plan.options.admin)
        assertEquals(plan, bundle.parsePlan(jsonObject(plan.json)))
        assertNull(bundle.parsePlan(validPlan(bundle)).options.admin)
        failed("PLAN_INVALID") { bundle.parsePlan(withAdmin(JsonObject(admin + ("password" to JsonPrimitive("never-save-this"))))) }
        failed("PLAN_INVALID") { bundle.parsePlan(withAdmin(JsonObject(admin + ("httpsPort" to JsonPrimitive(443))))) }
        failed("PLAN_INVALID") { bundle.parsePlan(withAdmin(JsonNull)) }
    }
    @Test fun resourceProfileIsValidatedAndPreservedInSavedPlan() {
        val bundle = bundle()
        fun profile(value: String): JsonObject {
            val data = JsonObject(validPlan(bundle).filterKeys { it != "hash" } + ("resourceProfile" to JsonPrimitive(value)))
            return JsonObject(data + ("hash" to JsonPrimitive(sha256(canonicalJson(data).toByteArray()))))
        }
        assertNull(bundle.parsePlan(validPlan(bundle)).resourceProfile)
        for (mode in listOf("standard", "compact-test")) {
            val parsed = bundle.parsePlan(profile(mode))
            assertEquals(mode, parsed.resourceProfile)
            assertEquals(parsed, bundle.parsePlan(jsonObject(parsed.json)))
        }
        failed("PLAN_INVALID") { bundle.parsePlan(profile("unbounded")) }
    }
    @Test fun missingDockerPluginsRequirePackageConsentWithoutClaimingDockerReplacement() {
        val bundle = bundle()
        for ((missingCompose, missingBuildx) in listOf(false to false, true to false, false to true, true to true)) {
            val docker = buildJsonObject {
                put("installed", true); put("version", "29.1.3")
                put("composeVersion", if (missingCompose) JsonNull else JsonPrimitive("2.40.3"))
                put("buildxVersion", if (missingBuildx) JsonNull else JsonPrimitive("0.30.1"))
                if (missingCompose) put("installCompose", true)
                if (missingBuildx) put("installBuildx", true)
            }
            val data = JsonObject(validPlan(bundle).filterKeys { it != "hash" } + ("docker" to docker))
            val signed = JsonObject(data + ("hash" to JsonPrimitive(sha256(canonicalJson(data).toByteArray()))))
            val parsed = bundle.parsePlan(signed)
            assertEquals(missingCompose || missingBuildx, parsed.installDocker)
            assertEquals(missingCompose || missingBuildx, parsed.installDockerPluginsOnly)
            assertEquals(listOfNotNull(if (missingCompose) "Compose" else null, if (missingBuildx) "Buildx" else null), parsed.missingDockerPlugins)
            assertEquals(parsed, bundle.parsePlan(jsonObject(parsed.json)))
        }
        val fresh = bundle.parsePlan(validPlan(bundle))
        assertTrue(fresh.installDocker)
        assertFalse(fresh.installDockerPluginsOnly)
        assertTrue(fresh.missingDockerPlugins.isEmpty())
    }
    @Test fun latestSourcePlanBindsRecipeArchiveVersionAndCommit() {
        val bundle = legacySourcePolicyBundle()
        val commit = "a".repeat(40)
        val lock = buildJsonObject {
            put("repository", "janickiy/meet-space"); put("channel", "release"); put("ref", "0.3.2"); put("version", "0.3.2")
            put("commit", commit); put("builtAt", "2026-10-16T02:23:09Z")
            put("sourceUrl", "https://codeload.github.com/janickiy/meet-space/tar.gz/$commit"); put("sourceSha256", "b".repeat(64))
            put("sourceFiles", bundle.manifest.getValue("sourceFiles"))
        }
        val release = JsonObject(bundle.manifest + lock.filterKeys { it in setOf("version", "commit", "builtAt", "sourceUrl", "sourceSha256", "sourceFiles") } + ("backendTag" to JsonPrimitive("0.3.2")))
        fun hash(plan: JsonObject): JsonObject {
            val data = JsonObject(plan.filterKeys { it != "hash" })
            return JsonObject(data + ("hash" to JsonPrimitive(sha256(canonicalJson(data).toByteArray()))))
        }
        val plan = hash(JsonObject(validPlan(bundle) + mapOf("sourceLock" to lock,
            "recipeSha256" to JsonPrimitive(sha256(canonicalJson(bundle.manifest).toByteArray())),
            "releaseSha256" to JsonPrimitive(sha256(canonicalJson(release).toByteArray())), "commit" to JsonPrimitive(commit), "releaseVersion" to JsonPrimitive("0.3.2"))))
        val parsed = bundle.parsePlan(plan)
        assertEquals(commit, parsed.commit); assertEquals("0.3.2", parsed.version); assertEquals("b".repeat(64), parsed.sourceSha256)
        assertEquals(parsed, bundle.parsePlan(jsonObject(parsed.json))) // Saved ticket requires no fresh lookup.
        for ((key, value) in mapOf("sourceUrl" to "https://untrusted.invalid/a", "repository" to "other/repo", "version" to "0.3.3", "sourceSha256" to "c".repeat(64))) {
            val changed = hash(JsonObject(plan + ("sourceLock" to JsonObject(lock + (key to JsonPrimitive(value))))))
            failed("PLAN_INVALID") { bundle.parsePlan(changed) }
        }
        failed("PLAN_INVALID") { bundle.parsePlan(hash(JsonObject(plan + ("recipeSha256" to JsonPrimitive("d".repeat(64)))))) }
    }
    @Test fun defaultBranchRecipeRejectsUnboundSourceSelectionOverrides() {
        val bundle = bundle()
        assertEquals("github-default-branch-v1", bundle.manifest.optional("sourcePolicy"))
        val data = JsonObject(validPlan(bundle).filterKeys { it != "hash" } + ("sourceLock" to buildJsonObject {}))
        val plan = JsonObject(data + ("hash" to JsonPrimitive(sha256(canonicalJson(data).toByteArray()))))
        failed("PLAN_INVALID") { bundle.parsePlan(plan) }
    }
    @Test fun currentBranchPlanKeepsBackendVersionAndCommitAndRejectsReleaseDowngrade() {
        val bundle = bundle()
        val commit = "a".repeat(40)
        val version = bundle.manifest.string("version").substringBefore("-source.").removePrefix("v") + "-source." + commit.take(12)
        val lock = buildJsonObject {
            put("repository", "janickiy/meet-space"); put("channel", "default-branch"); put("ref", "main"); put("version", version)
            put("commit", commit); put("builtAt", "2026-11-08T00:00:00Z")
            put("sourceUrl", "https://codeload.github.com/janickiy/meet-space/tar.gz/$commit"); put("sourceSha256", "b".repeat(64))
            put("sourceFiles", bundle.manifest.getValue("sourceFiles"))
        }
        val release = JsonObject(bundle.manifest + lock.filterKeys { it in setOf("version", "commit", "builtAt", "sourceUrl", "sourceSha256", "sourceFiles") } + ("backendTag" to JsonNull))
        val data = JsonObject(validPlan(bundle).filterKeys { it != "hash" } + mapOf("sourceLock" to lock,
            "recipeSha256" to JsonPrimitive(sha256(canonicalJson(bundle.manifest).toByteArray())),
            "releaseSha256" to JsonPrimitive(sha256(canonicalJson(release).toByteArray())), "commit" to JsonPrimitive(commit), "releaseVersion" to JsonPrimitive(version)))
        val plan = JsonObject(data + ("hash" to JsonPrimitive(sha256(canonicalJson(data).toByteArray()))))
        assertEquals(version, bundle.parsePlan(plan).version)
        val altered = JsonObject(data + ("sourceLock" to JsonObject(lock + ("channel" to JsonPrimitive("release")))))
        failed("PLAN_INVALID") { bundle.parsePlan(JsonObject(altered + ("hash" to JsonPrimitive(sha256(canonicalJson(altered).toByteArray()))))) }
    }
    @Test fun archivedRecipeOnlyResumesAnExactlyMatchedSignedPlan() {
        val current = bundle()
        val previous = InstallerBundle(InstallerBundle.names.associateWith { File("../../installer/legacy/0.5.2/$it").readBytes() })
        val registry = InstallerBundles(current, listOf(previous))
        val oldPlan = validPlan(previous)
        assertEquals(previous.parsePlan(oldPlan), registry.parse(oldPlan, allowHistorical = true))
        assertSame(previous, registry.forPlan(oldPlan, allowHistorical = true))
        assertSame(current, registry.forPlan(validPlan(current), allowHistorical = false))
        failed("PLAN_INVALID") { registry.parse(oldPlan, allowHistorical = false) }
        val tampered = JsonObject(oldPlan + ("commit" to JsonPrimitive("e".repeat(40))))
        failed("PLAN_INVALID") { registry.parse(tampered, allowHistorical = true) }
        val data = JsonObject(oldPlan.filterKeys { it != "hash" } + ("releaseSha256" to JsonPrimitive("f".repeat(64))))
        failed("PLAN_INVALID") { registry.parse(JsonObject(data + ("hash" to JsonPrimitive(sha256(canonicalJson(data).toByteArray())))), allowHistorical = true) }
        assertThrows(IllegalArgumentException::class.java) { InstallerBundles(current, listOf(legacySourcePolicyBundle())) }
    }
    @Test fun archivedBuild43PrebuiltTicketKeepsItsOriginalRepository() {
        val current = bundle()
        val previous = InstallerBundle(InstallerBundle.names.associateWith { File("../../installer/legacy/0.6.0-build43/$it").readBytes() })
        val registry = InstallerBundles(current, listOf(previous))
        val oldPlan = prebuiltPlan(previous)
        assertNull(previous.manifest.optional("prebuiltRepository"))
        assertEquals("janickiy/meet-space", oldPlan.getValue("imageLock").jsonObject.string("repository"))
        assertEquals(previous.parsePlan(oldPlan), registry.parse(oldPlan, allowHistorical = true))
        assertSame(previous, registry.forPlan(oldPlan, allowHistorical = true))
        failed("PLAN_INVALID") { registry.parse(oldPlan, allowHistorical = false) }
        val image = oldPlan.getValue("imageLock").jsonObject
        val changed = rehashPlan(JsonObject(oldPlan + ("imageLock" to JsonObject(image +
            ("repository" to JsonPrimitive("janickiy/meetspace_docker_built"))))))
        failed("PLAN_INVALID") { registry.parse(changed, allowHistorical = true) }
    }
    @Test fun archivedBuild45TicketStillAcceptsItsFrozenExactRelease() = assertArchivedExactRelease("0.6.1-build45")
    @Test fun archivedBuild46TicketStillAcceptsItsFrozenExactRelease() = assertArchivedExactRelease("0.6.1-build46")

    @Test fun alternateLoopbackIsInternalAndMustMatchTheNewPolicy() {
        val bundle = bundle()
        val base = separatePlan(validPlan(bundle), adminPort = 19081)
        fun shared(port: Int) = rehashPlan(JsonObject(base + mapOf(
            "ingress" to buildJsonObject { put("mode", "nginx"); put("loopbackPort", port) },
            "ports" to separatePlan(base, port = 443, adminPort = 19081).getValue("ports")
        )))
        val plan = bundle.parsePlan(shared(19082))
        assertEquals(19082, plan.nginxProxyPort)
        assertEquals("https://example.com", plan.publicOrigin)
        for (port in listOf(19079, 19081, 19180)) failed("PLAN_INVALID") { bundle.parsePlan(shared(port)) }
    }

    @Test fun archivedNginxAndDirectTicketsKeepStandardHttps() {
        val previous = InstallerBundle(InstallerBundle.names.associateWith { File("../../installer/legacy/0.6.23/$it").readBytes() })
        val registry = InstallerBundles(bundle(), listOf(previous))
        val original = prebuiltPlan(previous)
        val direct = registry.parse(original, allowHistorical = true)
        assertEquals("https://example.com", direct.publicOrigin)
        assertNull(direct.owner443)
        val options = JsonObject(original.getValue("options").jsonObject + ("allowSharedNginx" to JsonPrimitive(true)))
        val ingress = buildJsonObject { put("mode", "nginx"); put("loopbackPort", 19080) }
        val saved = rehashPlan(JsonObject(original + mapOf("options" to options, "ingress" to ingress)))
        val shared = registry.parse(saved, allowHistorical = true)
        assertEquals(19080, shared.nginxProxyPort)
        assertEquals("https://example.com", shared.publicOrigin)
        assertEquals("nginx", shared.httpMode)
        assertEquals("Nginx", shared.owner443)
        assertSame(previous, registry.forPlan(saved, allowHistorical = true))
        failed("PLAN_INVALID") { registry.parse(saved, allowHistorical = false) }
    }

    private fun assertArchivedExactRelease(folder: String) {
        val previous = InstallerBundle(InstallerBundle.names.associateWith { File("../../installer/legacy/$folder/$it").readBytes() })
        val original = prebuiltPlan(previous)
        val version = original.string("releaseVersion")
        val exact = rehashPlan(JsonObject(original + ("options" to JsonObject(original.getValue("options").jsonObject +
            ("imageRelease" to JsonPrimitive(version))))))
        val registry = InstallerBundles(bundle(), listOf(previous))
        val parsed = registry.parse(exact, allowHistorical = true)
        assertEquals(previous.manifest, registry.forPlan(exact, allowHistorical = true).manifest)
        assertEquals(version, parsed.options.imageRelease)
        assertEquals(version, parsed.version)
        assertEquals(parsed, registry.parse(jsonObject(parsed.json), allowHistorical = true))
        assertEquals("janickiy/meetspace_docker_built", exact.getValue("imageLock").jsonObject.string("repository"))
        assertEquals("janickiy/meet-space", exact.getValue("sourceLock").jsonObject.string("repository"))
    }
    @Test fun signedArtifactRepositoryRejectsUnknownHostsCredentialsAndNonStrings() {
        for (value in listOf<JsonElement>(JsonPrimitive("other/repository"), JsonPrimitive("https://github.com/janickiy/meetspace_docker_built"),
            JsonPrimitive("token@github.com/janickiy/meetspace_docker_built"), JsonPrimitive(true), JsonNull, JsonArray(emptyList()))) {
            failed("RELEASE_INVALID") { signedRecipeBundle { JsonObject(it + ("prebuiltRepository" to value)) } }
        }
        val unsigned = files().toMutableMap()
        unsigned["release.json"] = JsonObject(jsonObject(unsigned.getValue("release.json").toString(Charsets.UTF_8)) +
            ("prebuiltRepository" to JsonPrimitive("janickiy/meet-space"))).toString().toByteArray()
        failed("RELEASE_INVALID") { InstallerBundle(unsigned) }
    }
    @Test fun artifactRepositoryDoesNotReplaceSourceIdentityOrConcreteReleaseVersion() {
        val bundle = artifactRepositoryBundle()
        val plan = prebuiltPlan(bundle)
        val source = plan.getValue("sourceLock").jsonObject
        val image = plan.getValue("imageLock").jsonObject
        assertEquals("janickiy/meet-space", source.string("repository"))
        assertTrue(source.string("sourceUrl").startsWith("https://codeload.github.com/janickiy/meet-space/"))
        assertEquals("janickiy/meetspace_docker_built", image.string("repository"))
        assertEquals("v0.4.0-prebuilt.test.1", image.string("version"))
        assertEquals(source.string("commit"), image.string("commit"))
        val parsed = bundle.parsePlan(plan)
        assertEquals("latest", parsed.options.imageRelease)
        assertEquals(parsed, bundle.parsePlan(jsonObject(parsed.json)))
        val differentSource = JsonObject(source + ("repository" to JsonPrimitive("janickiy/meetspace_docker_built")))
        failed("PLAN_INVALID") { bundle.parsePlan(rehashPlan(JsonObject(plan + ("sourceLock" to differentSource)))) }
        val version = image.string("version")
        val oldUrl = "https://github.com/janickiy/meet-space/releases/download/$version/meetspace-$version-linux-arm64.tar.gz"
        val alterations = listOf(
            mapOf("repository" to JsonPrimitive("janickiy/meet-space"), "url" to JsonPrimitive(oldUrl)),
            mapOf("url" to JsonPrimitive(oldUrl)),
            mapOf("url" to JsonPrimitive(image.string("url").replace("github.com/", "github.com.evil.test/"))),
            mapOf("url" to JsonPrimitive(image.string("url").replace("/download/$version/", "/download/latest/"))),
            mapOf("repository" to JsonPrimitive("other/repository")))
        for (alteration in alterations) {
            val changed = rehashPlan(JsonObject(plan + ("imageLock" to JsonObject(image + alteration))))
            failed("PLAN_INVALID") { bundle.parsePlan(changed) }
        }
    }
    @Test fun prebuiltPlanPreservesModeArtifactAndFrozenVersionAcrossReopen() {
        val bundle = bundle()
        val plan = prebuiltPlan(bundle)
        val parsed = bundle.parsePlan(plan)
        assertEquals(InstallImageMode.IMAGES, parsed.options.imageMode)
        assertEquals("latest", parsed.options.imageRelease)
        assertEquals("v0.4.0-prebuilt.test.1", parsed.version)
        assertEquals("b".repeat(64), parsed.imageArchiveSha256)
        assertEquals(1024L, parsed.imageArchiveBytes)
        assertEquals(parsed, bundle.parsePlan(jsonObject(parsed.json)))
        assertEquals(InstallImageMode.SOURCE, bundle.parsePlan(validPlan(bundle)).options.imageMode)
    }
    @Test fun prebuiltPlanRejectsModeArchiveUrlPlatformAndCommitChanges() {
        val bundle = bundle(); val plan = prebuiltPlan(bundle)
        fun rehash(value: JsonObject): JsonObject {
            val data = JsonObject(value.filterKeys { it != "hash" })
            return JsonObject(data + ("hash" to JsonPrimitive(sha256(canonicalJson(data).toByteArray()))))
        }
        val lock = plan.getValue("imageLock").jsonObject
        for ((key, value) in mapOf("url" to "https://untrusted.invalid/images.tar.gz", "platform" to "linux/amd64",
            "commit" to "c".repeat(40), "sha256" to "bad", "version" to "v9.0.0")) {
            failed("PLAN_INVALID") { bundle.parsePlan(rehash(JsonObject(plan + ("imageLock" to JsonObject(lock + (key to JsonPrimitive(value))))))) }
        }
        failed("PLAN_INVALID") { bundle.parsePlan(rehash(JsonObject(plan.filterKeys { it != "imageLock" }))) }
        val options = plan.getValue("options").jsonObject
        failed("PLAN_INVALID") { bundle.parsePlan(rehash(JsonObject(plan + ("options" to JsonObject(options + ("imageMode" to JsonPrimitive("source"))))))) }
    }
    private fun prebuiltPlan(bundle: InstallerBundle): JsonObject {
        val version = "v0.4.0-prebuilt.test.1"; val commit = "a".repeat(40)
        val repository = bundle.manifest.optional("prebuiltRepository") ?: "janickiy/meet-space"
        val source = buildJsonObject {
            put("repository", "janickiy/meet-space"); put("channel", "prebuilt"); put("ref", version); put("version", version)
            put("commit", commit); put("builtAt", "2026-10-23T00:00:00Z")
            put("sourceUrl", "https://codeload.github.com/janickiy/meet-space/tar.gz/$commit"); put("sourceSha256", "c".repeat(64))
            put("sourceFiles", bundle.manifest.getValue("sourceFiles"))
        }
        val release = JsonObject(bundle.manifest + source.filterKeys { it in setOf("version", "commit", "builtAt", "sourceUrl", "sourceSha256", "sourceFiles") } + ("backendTag" to JsonPrimitive(version)))
        val image = buildJsonObject {
            put("repository", repository); put("version", version); put("commit", commit); put("platform", "linux/arm64")
            put("url", "https://github.com/$repository/releases/download/$version/meetspace-$version-linux-arm64.tar.gz")
            put("sha256", "b".repeat(64)); put("indexSha256", "d".repeat(64)); put("sizeBytes", 1024)
        }
        val original = validPlan(bundle)
        val options = JsonObject(original.getValue("options").jsonObject + mapOf("imageMode" to JsonPrimitive("images"), "imageRelease" to JsonPrimitive("latest")))
        val data = JsonObject(original.filterKeys { it != "hash" } + mapOf("sourceLock" to source, "imageLock" to image, "options" to options,
            "recipeSha256" to JsonPrimitive(sha256(canonicalJson(bundle.manifest).toByteArray())),
            "releaseSha256" to JsonPrimitive(sha256(canonicalJson(release).toByteArray())), "commit" to JsonPrimitive(commit), "releaseVersion" to JsonPrimitive(version)))
        return JsonObject(data + ("hash" to JsonPrimitive(sha256(canonicalJson(data).toByteArray()))))
    }
    @Test fun completedRequiresAllCheckpointsAndCorrectJobIdentity() {
        val plan = bundle().parsePlan(validPlan(bundle())); val ticket = InstallTicket(SshEndpoint("example.com",22,"root"), plan, "6f0f7f66-ea40-406e-a582-98bb9df557ca")
        val status = buildJsonObject {
            put("jobId",ticket.jobId); put("planHash",ticket.planHash); put("commit",plan.commit); put("domain",plan.options.domain)
            put("state","completed"); put("phase","readiness"); put("errorCode",JsonNull); put("completedPhases",JsonArray(installPhases.map(::JsonPrimitive))); put("events",JsonArray(emptyList()))
        }
        assertEquals("completed",parseInstallStatus(status,ticket).state)
        failed("INVALID_RESPONSE") { parseInstallStatus(JsonObject(status + ("completedPhases" to JsonArray(emptyList()))),ticket) }
        failed("INVALID_RESPONSE") { parseInstallStatus(JsonObject(status + ("jobId" to JsonPrimitive("other"))),ticket) }
    }
    @Test fun installerWorkLeavesCallerAndCleansBuffersOnCancellation() = runBlocking<Unit> {
        val caller = Thread.currentThread()
        val worker = CompletableDeferred<Thread>()
        val credentials = SshCredentials.Password(ByteArray(4) { 1 })
        val smtp = ByteArray(4) { 2 }
        val admin = ByteArray(4) { 3 }
        val operation = launch {
            installerOperation(credentials, smtp, admin) {
                worker.complete(Thread.currentThread())
                awaitCancellation()
            }
        }
        try {
            assertNotSame(caller, withTimeout(5_000) { worker.await() })
        } finally { operation.cancelAndJoin() }
        assertTrue(operation.isCancelled)
        for (bytes in listOf(credentials.password, smtp, admin)) assertArrayEquals(ByteArray(bytes.size), bytes)
    }

    @Test fun ownTimeoutBecomesRecoveryFailure() = runTest {
        try { boundedInstallerRequest { delay(60_001) }; fail("Expected timeout") }
        catch (failure: SshFailure) { assertEquals(SshFailureKind.TIMEOUT,failure.kind) }
    }
    @Test fun callerCancellationRemainsCancellation() = runTest {
        var converted=false;var entered=false
        val operation=launch(start=CoroutineStart.UNDISPATCHED) { try { boundedInstallerRequest { entered=true;delay(60_001) } } catch (_: SshFailure) { converted=true } }
        assertTrue(entered);operation.cancelAndJoin();assertFalse(converted)
    }
    @Test fun parentDeadlineIsNotConvertedIntoASshError() = runTest {
        var converted=false
        try { withTimeout(10) { try { boundedInstallerRequest { delay(1000) } } catch (_: SshFailure) { converted=true } } }
        catch (_: TimeoutCancellationException) { }
        assertFalse(converted)
    }
    private fun validPlan(bundle: InstallerBundle, email: String = "owner@example.com"): JsonObject {
        val data = buildJsonObject {
            put("releaseSha256",sha256(canonicalJson(bundle.manifest).toByteArray())); put("commit",bundle.manifest.string("commit")); put("releaseVersion",bundle.manifest.string("version"))
            put("options",buildJsonObject { put("domain","example.com"); put("publicIpv4","8.8.8.8"); put("acmeEmail",email) })
            put("platform",buildJsonObject { put("arch","arm64") });put("docker",buildJsonObject { put("installed",false) });put("expiresAt",2000000000)
        }
        return JsonObject(data + ("hash" to JsonPrimitive(sha256(canonicalJson(data).toByteArray()))))
    }
}
