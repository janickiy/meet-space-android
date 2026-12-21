package com.meetspace.app

import androidx.lifecycle.ViewModelStore
import com.meetspace.core.model.*
import com.meetspace.core.ssh.SshInstallerRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.test.*
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class InstallerViewModelTest {
    private val dispatcher = StandardTestDispatcher()
    @Before fun setup() { Dispatchers.setMain(dispatcher) }
    @After fun teardown() { Dispatchers.resetMain() }
    private val endpoint = SshEndpoint("vps.example.com",22,"root")
    private val options = InstallOptions("meet.example.com", "8.8.8.8", "owner@example.com", admin = InstallAdminOptions())
    private val adminPassword = "test-only-admin"
    private val plan get() = InstallPlan("{}","a".repeat(64),"v0.4.0-source.test","b".repeat(40),options,"arm64",true,Long.MAX_VALUE)
    private val hostKey = SshHostKey("ssh-ed25519", "test-key", "SHA256:test-key")
    private fun verified(target: SshEndpoint = endpoint, domain: String = options.domain, bytes: ByteArray = "test-only".toByteArray()) =
        VerifiedInstallationAccess(SshRequest(target, domain), hostKey, SshCredentials.Password(bytes), 0) { 0 }
    private fun setupModel(repo: Fake): InstallerViewModel = InstallerViewModel(repo).also { it.foreground(true); it.start(endpoint,options.domain); it.authenticate(options,"test-only",false) }
    @Test fun pastedHttpsAddressUsesVerifiedDomainWithoutRequestingAnotherSshPassword() = runTest(dispatcher) {
        val repo = Fake()
        val model = InstallerViewModel(repo)
        model.start(endpoint, options.domain, verified()); runCurrent()
        model.authenticate(options.copy(domain = "https://MEET.EXAMPLE.COM/"), "", false); runCurrent()
        assertNull(model.state.value.error)
        assertFalse(model.state.value.needsAccess)
        assertEquals(options.domain, model.state.value.plan?.options?.domain)
        assertEquals(InstallScreen.PLAN, model.state.value.screen)
        model.detach()
    }
    @Test fun portSelectionCannotChangeConfirmedDomain() = runTest(dispatcher) {
        val repo = Fake().apply { substitutedDomain = "other.example.com" }
        val model = setupModel(repo)
        runCurrent()
        assertEquals("PLAN_INVALID", model.state.value.errorCode)
        assertNull(model.state.value.plan)
        assertEquals(0, repo.applyCount)
        model.detach()
    }
    @Test fun noApplyWithoutEachConsent() = runTest(dispatcher) {
        val repo=Fake();val model=setupModel(repo);runCurrent()
        model.apply(false, true, true, adminPassword = adminPassword)
        model.apply(true, false, true, adminPassword = adminPassword)
        model.apply(true, true, false, adminPassword = adminPassword);runCurrent()
        assertEquals(0,repo.applyCount); assertEquals(InstallScreen.PLAN,model.state.value.screen);model.detach()
    }
    @Test fun newInstallDefaultsToSourceWithAdminAndCanChangeModeWithoutAnotherSshPassword() = runTest(dispatcher) {
        val repo = Fake(); val model = InstallerViewModel(repo)
        model.start(endpoint, options.domain, verified()); runCurrent()
        assertEquals(InstallImageMode.SOURCE, model.state.value.options.imageMode)
        assertEquals(InstallAdminOptions(), model.state.value.options.admin)
        val images = options.copy(imageMode = InstallImageMode.IMAGES, admin = null)
        model.authenticate(images, "", false); runCurrent()
        assertEquals(InstallImageMode.IMAGES, model.state.value.plan?.options?.imageMode)
        assertEquals(InstallAdminOptions(), repo.plannedOptions.single().admin)
        model.editOptions()
        assertEquals(InstallScreen.ACCESS, model.state.value.screen)
        assertFalse(model.state.value.needsAccess); assertNull(model.state.value.plan)
        model.authenticate(options.copy(admin = null), "", false); runCurrent()
        assertEquals(InstallImageMode.SOURCE, model.state.value.plan?.options?.imageMode)
        assertEquals(InstallAdminOptions(), repo.plannedOptions.last().admin)
        assertEquals(2, repo.planCalls); assertEquals(0, repo.applyCount)
        model.detach()
    }
    @Test fun newPlansRequestLatestWithStaleOptionsForManualAndVerifiedAccess() = runTest(dispatcher) {
        val stale = options.copy(imageMode = InstallImageMode.IMAGES, imageRelease = "v0.4.0-prebuilt.test.1")
        for (verifiedAccess in listOf(false, true)) {
            val repo = Fake(); val model = InstallerViewModel(repo)
            model.start(endpoint, options.domain, if (verifiedAccess) verified() else null); runCurrent()
            model.authenticate(stale, if (verifiedAccess) "" else "test-only", false); runCurrent()
            assertEquals(stale.copy(imageRelease = "latest"), repo.plannedOptions.single())
            assertEquals("latest", model.state.value.options.imageRelease)
            assertEquals("latest", model.state.value.plan?.options?.imageRelease)
            assertEquals("v0.4.0-prebuilt.test.1", stale.imageRelease)
            model.detach()
        }
    }
    @Test fun savedLegacyPlanWithoutAdminSurvivesReconnectAndResume() = runTest(dispatcher) {
        val frozen = plan.copy(options = options.copy(imageMode = InstallImageMode.IMAGES,
            imageRelease = "v0.4.0-prebuilt.test.1", admin = null))
        val ticket = InstallTicket(endpoint, frozen, "6f0f7f66-ea40-406e-a582-98bb9df557ca")
        val repo = Fake().apply { saved = ticket; remoteState = "needs_recovery" }
        val model = InstallerViewModel(repo); runCurrent()
        model.reconnect(); model.authenticate(options, "test-only", false); runCurrent()
        model.control("resume"); runCurrent()
        assertEquals(0, repo.planCalls)
        assertEquals(listOf("status", "resume"), repo.controls)
        assertEquals(ticket, model.state.value.ticket)
        assertEquals(frozen.options, model.state.value.options)
        assertEquals(ticket, repo.saved)
        model.detach()
    }
    @Test fun absentLegacyJobMustRefreshWithAdminBeforeApplying() = runTest(dispatcher) {
        val frozen = plan.copy(options = options.copy(imageMode = InstallImageMode.IMAGES,
            imageRelease = "v0.4.0-prebuilt.test.1", admin = null))
        val ticket = InstallTicket(endpoint, frozen, "6f0f7f66-ea40-406e-a582-98bb9df557ca")
        val repo = Fake().apply { saved = ticket; missing = true }
        val model = InstallerViewModel(repo); runCurrent()
        model.reconnect(); model.authenticate(options, "test-only", false); runCurrent()
        assertEquals("STATE_UNAVAILABLE", model.state.value.errorCode)
        model.apply(true, true, true, adminPassword = adminPassword); runCurrent()
        assertEquals(0, repo.applyCount)
        assertEquals(ticket, repo.saved)
        model.refreshMissingPlan(); runCurrent()
        val expected = frozen.options.copy(imageRelease = "latest", admin = InstallAdminOptions())
        assertEquals(expected, repo.plannedOptions.single())
        assertEquals(expected, model.state.value.options)
        assertEquals(expected, model.state.value.plan?.options)
        assertNull(model.state.value.ticket); assertNull(repo.saved); assertEquals(0, repo.applyCount)
        model.detach()
    }
    @Test fun runningJobCannotChangeItsImageMode() = runTest(dispatcher) {
        val repo = Fake(); val model = setupModel(repo); runCurrent()
        model.apply(true, true, true, adminPassword = adminPassword); runCurrent()
        val before = model.state.value
        model.editOptions()
        assertEquals(before.ticket, model.state.value.ticket)
        assertEquals(before.screen, model.state.value.screen)
        model.detach()
    }
    @Test fun smtpSecretIsApplyOnlyAndErasedAfterSuccessOrLostResponse() = runTest(dispatcher) {
        val smtp = InstallSmtpOptions("smtp.example.com",465,"meet@example.com","smtp-user","tls")
        for (lostResponse in listOf(false,true)) {
            val repo=Fake().apply { loseApply=lostResponse };val model=InstallerViewModel(repo)
            model.start(endpoint,options.domain);model.authenticate(options.copy(smtp=smtp),"ssh-test-only",false);runCurrent()
            assertEquals(smtp,model.state.value.plan?.options?.smtp)
            assertNull(repo.smtpBuffer)
            model.apply(true,true,true, adminPassword = adminPassword);runCurrent();assertEquals(0,repo.applyCount)
            model.apply(true,true,true,"smtp-test-only", adminPassword);runCurrent()
            assertEquals(1,repo.applyCount);assertEquals("smtp-test-only",repo.smtpReceived)
            assertTrue(repo.smtpBuffer!!.all { it==0.toByte() })
            assertFalse(repo.saved.toString().contains("smtp-test-only"))
            model.detach()
        }
    }
    @Test fun adminSecretIsApplyOnlyAndErasedAfterSuccessOrLostResponse() = runTest(dispatcher) {
        val admin = InstallAdminOptions("owner+admin@example.com", 9443)
        for (lostResponse in listOf(false, true)) {
            val repo = Fake().apply { loseApply = lostResponse }
            val model = InstallerViewModel(repo)
            model.start(endpoint, options.domain, verified()); runCurrent()
            model.authenticate(options.copy(admin = admin), "", false); runCurrent()
            assertEquals(admin, model.state.value.plan?.options?.admin)
            assertNull(repo.adminBuffer)
            for (invalid in listOf("", "1234567", "😀".repeat(7), "a".repeat(129), "password\n")) {
                model.apply(true, true, true, adminPassword = invalid); runCurrent()
                assertEquals(0, repo.applyCount)
            }
            val password = "Пароль только для теста 123"
            model.apply(true, true, true, adminPassword = password); runCurrent()
            assertEquals(1, repo.applyCount); assertEquals(password, repo.adminReceived)
            assertTrue(repo.adminBuffer!!.all { it == 0.toByte() })
            assertFalse(repo.saved.toString().contains(password))
            assertFalse(model.state.value.toString().contains(password))
            assertTrue(repo.hostKeys.all { it == hostKey })
            model.detach()
        }
    }
    @Test fun adminSecretErasedWhenApplyIsCancelledAndResumeDoesNotAskForItAgain() = runTest(dispatcher) {
        val repo = Fake().apply { applyGate = CompletableDeferred() }
        val model = InstallerViewModel(repo)
        model.start(endpoint, options.domain, verified()); runCurrent()
        model.authenticate(options.copy(admin = InstallAdminOptions()), "", false); runCurrent()
        model.apply(true, true, true, adminPassword = adminPassword); runCurrent()
        assertEquals(1, repo.applyCount)
        val saved = repo.saved
        model.detach(); runCurrent()
        assertTrue(repo.adminBuffer!!.all { it == 0.toByte() })
        model.reconnect(); runCurrent()
        model.authenticate(options, "ssh-test-only", false); runCurrent()
        model.control("resume"); runCurrent()
        assertEquals(saved, model.state.value.ticket)
        assertEquals("resume", repo.lastControl)
        assertEquals(1, repo.applyCount)
        model.detach()
    }
    @Test fun verifiedIpAccessReviewsSmtpWithoutSecondPasswordAndStillRequiresConsent() = runTest(dispatcher) {
        val target = endpoint.copy(host = "8.8.8.8")
        val original = "test-only".toByteArray()
        val repo = Fake(); val model = InstallerViewModel(repo)
        val transfer = verified(target, bytes = original)
        model.start(target, options.domain, transfer); runCurrent()
        assertEquals(InstallScreen.ACCESS, model.state.value.screen)
        assertEquals(0, repo.planCalls)
        model.authenticate(options, "", false); runCurrent()
        model.start(target, options.domain) // A duplicate wizard tap must not reopen access.
        runCurrent()
        assertEquals(InstallScreen.PLAN, model.state.value.screen)
        assertFalse(model.state.value.needsAccess); assertEquals(1, repo.planCalls)
        assertEquals(listOf(hostKey), repo.hostKeys)
        assertEquals(0, repo.applyCount); assertNull(repo.saved)
        assertTrue(original.any { it != 0.toByte() })
        assertTrue(repo.captured.all { it.password.all { byte -> byte == 0.toByte() } })
        assertNull(transfer.take(SshRequest(target, options.domain)))
        model.apply(false, true, true, adminPassword = adminPassword); runCurrent(); assertEquals(0, repo.applyCount)
        model.apply(true, true, true, adminPassword = adminPassword); runCurrent(); assertEquals(1, repo.applyCount)
        assertTrue(repo.hostKeys.all { it == hostKey })
        model.detach(); assertTrue(original.all { it == 0.toByte() })
    }

    @Test fun verifiedHostNameAsksOnlyForIpAndUsesExistingAccess() = runTest(dispatcher) {
        val repo = Fake(); val model = InstallerViewModel(repo)
        model.start(endpoint, options.domain, verified()); runCurrent()
        assertEquals(InstallScreen.ACCESS, model.state.value.screen)
        assertFalse(model.state.value.needsAccess); assertEquals(0, repo.planCalls)
        model.authenticate(options, "", false); runCurrent()
        assertEquals(1, repo.planCalls); assertEquals(InstallScreen.PLAN, model.state.value.screen)
        assertEquals(hostKey, repo.hostKeys.single()); model.detach()
    }

    @Test fun verifiedPrivateKeyAndPassphrasePrepareWithoutReimportAndAreErasedOnDetach() = runTest(dispatcher) {
        val target = endpoint.copy(host = "8.8.8.8")
        val bytes = "test-private-key".toByteArray(); val phrase = "test-passphrase".toByteArray()
        val transfer = VerifiedInstallationAccess(SshRequest(target, options.domain), hostKey,
            SshCredentials.PrivateKey(bytes, phrase), 0) { 0 }
        val repo = Fake(); val model = InstallerViewModel(repo)
        model.start(target, options.domain, transfer); runCurrent()
        model.authenticate(options, "", false); runCurrent()
        assertEquals(1, repo.planCalls); assertFalse(model.state.value.needsAccess)
        val copy = repo.allCaptured.single() as SshCredentials.PrivateKey
        assertTrue(copy.key.all { it == 0.toByte() }); assertTrue(copy.passphrase.all { it == 0.toByte() })
        assertTrue(bytes.any { it != 0.toByte() }); assertTrue(phrase.any { it != 0.toByte() })
        model.detach()
        assertTrue(bytes.all { it == 0.toByte() }); assertTrue(phrase.all { it == 0.toByte() })
    }

    @Test fun waitingForHostnameIpExpiresTransferredAccessWithoutContactingServer() = runTest(dispatcher) {
        val bytes = "test-only".toByteArray(); val repo = Fake(); val model = InstallerViewModel(repo)
        model.start(endpoint, options.domain, verified(bytes = bytes)); runCurrent()
        advanceTimeBy(VerifiedInstallationAccess.TTL_MILLIS); runCurrent()
        assertEquals(0, repo.planCalls); assertTrue(model.state.value.needsAccess)
        assertTrue(bytes.all { it == 0.toByte() }); assertNotNull(model.state.value.error)
        model.detach()
    }

    @Test fun closingViewModelErasesTransferredAccess() = runTest(dispatcher) {
        val bytes = "test-only".toByteArray(); val model = InstallerViewModel(Fake())
        val store = ViewModelStore().apply { put("install", model) }
        model.start(endpoint, options.domain, verified(bytes = bytes)); runCurrent()
        store.clear(); runCurrent()
        assertTrue(bytes.all { it == 0.toByte() }); assertTrue(model.state.value.needsAccess)
        assertFalse(model.state.value.active)
    }

    @Test fun changedDomainCannotReuseVerifiedHostNameAccess() = runTest(dispatcher) {
        val original = "test-only".toByteArray(); val repo = Fake(); val model = InstallerViewModel(repo)
        model.start(endpoint, options.domain, verified(bytes = original)); runCurrent()
        model.authenticate(options.copy(domain = "different.example.com"), "", false); runCurrent()
        assertEquals(0, repo.planCalls); assertTrue(model.state.value.needsAccess)
        assertTrue(original.all { it == 0.toByte() }); model.detach()
    }

    @Test fun mismatchedTransferCannotAuthenticateAndIsErased() = runTest(dispatcher) {
        val original = "test-only".toByteArray(); val repo = Fake(); val model = InstallerViewModel(repo)
        model.start(endpoint.copy(user = "other"), options.domain, verified(bytes = original)); runCurrent()
        assertTrue(model.state.value.needsAccess); assertEquals(0, repo.planCalls)
        assertTrue(original.all { it == 0.toByte() }); model.detach()
    }

    @Test fun savedJobOnAnotherEndpointNeverReceivesTransferredCredentialsEvenDuringPendingLoad() = runTest(dispatcher) {
        val gate = CompletableDeferred<Unit>()
        val repo = Fake().apply { saved = InstallTicket(endpoint.copy(user = "other"), plan, "6f0f7f66-ea40-406e-a582-98bb9df557ca"); pendingGate = gate }
        val original = "test-only".toByteArray(); val target = endpoint.copy(host = "8.8.8.8")
        val model = InstallerViewModel(repo)
        model.start(target, options.domain, verified(target, bytes = original)); runCurrent()
        model.authenticate(options, "", false); runCurrent()
        assertTrue(model.state.value.busy)
        gate.complete(Unit); runCurrent()
        assertEquals(0, repo.planCalls); assertTrue(repo.controls.isEmpty())
        assertEquals(repo.saved!!.endpoint, model.state.value.endpoint)
        assertTrue(model.state.value.needsAccess); assertTrue(original.all { it == 0.toByte() })
        model.detach()
    }

    @Test fun matchingPendingJobIsReconciledReadOnlyWithTransferredAccess() = runTest(dispatcher) {
        val repo = Fake().apply { saved = InstallTicket(endpoint, plan, "6f0f7f66-ea40-406e-a582-98bb9df557ca") }
        val model = InstallerViewModel(repo); runCurrent()
        model.start(endpoint, options.domain, verified()); runCurrent()
        assertEquals(0, repo.planCalls); assertEquals(listOf("status"), repo.controls)
        assertEquals(listOf(hostKey), repo.hostKeys); assertEquals(0, repo.applyCount)
        assertFalse(model.state.value.needsAccess); model.detach()
    }

    @Test fun lateCancelledPlanCannotOverwriteNewSessionOrRetainOldSecret() = runTest(dispatcher) {
        val gate = CompletableDeferred<Unit>(); val target = endpoint.copy(host = "8.8.8.8")
        val repo = Fake().apply { planGate = gate; ignorePlanCancellation = true }
        val model = InstallerViewModel(repo); val oldBytes = "old-test-only".toByteArray()
        model.start(target, options.domain, verified(target, bytes = oldBytes)); runCurrent()
        model.authenticate(options, "", false); runCurrent()
        model.detach(); assertTrue(oldBytes.all { it == 0.toByte() })
        repo.planGate = null; repo.ignorePlanCancellation = false
        model.start(endpoint, options.domain); runCurrent()
        gate.complete(Unit); runCurrent()
        assertEquals(endpoint, model.state.value.endpoint); assertEquals(InstallScreen.ACCESS, model.state.value.screen)
        assertNull(model.state.value.plan); assertFalse(model.state.value.busy); assertTrue(model.state.value.needsAccess)
        assertTrue(repo.captured.all { it.password.all { byte -> byte == 0.toByte() } })
        model.detach()
    }

    @Test fun completedCancelAndErrorsEraseTransferredOriginal() = runTest(dispatcher) {
        for (outcome in listOf("completed", "cancelled", "failed", "cancel", "error")) {
            val target = endpoint.copy(host = "8.8.8.8"); val bytes = "test-only".toByteArray()
            val repo = Fake(); val model = InstallerViewModel(repo)
            if (outcome == "error") repo.planFailure = "SOURCE_INVALID"
            model.start(target, options.domain, verified(target, bytes = bytes)); runCurrent()
            model.authenticate(options, "", false); runCurrent()
            if (outcome != "error") {
                repo.remoteState = if (outcome == "cancel") "running" else outcome
                model.apply(true, true, true, adminPassword = adminPassword); runCurrent()
                if (outcome == "cancel") { model.control("cancel"); runCurrent() }
            }
            assertTrue("$outcome must erase original", bytes.all { it == 0.toByte() })
            assertTrue(model.state.value.needsAccess); model.detach()
        }
    }
    @Test fun rejectedPlanStaysOnAccessClearsCredentialsAndExplainsRecovery() = runTest(dispatcher) {
        val guidance = mapOf(
            "INVALID_REQUEST" to listOf("Обновите Android-приложение", "повторите получение плана"),
            "SOURCE_INVALID" to listOf("GitHub", "некорректные данные", "Повторите получение плана"),
            "SOURCE_INCOMPATIBLE" to listOf("несовместима", "Обновите Android-приложение"),
            "UNPINNED_BASE_IMAGE" to listOf("несовместима", "Обновите Android-приложение"),
            "DISK_SPACE" to listOf("18 ГиБ", "рекомендуется 30 ГиБ", "Освободите место"),
            "RESOURCES_INSUFFICIENT" to listOf("2 CPU", "4 ГБ RAM", "3 ГиБ", "рекомендуются 4 CPU и 8 ГБ RAM"),
            "UNSUPPORTED_PLATFORM" to listOf("Ubuntu 22.04 и 24.04 LTS", "systemd", "amd64 или arm64"),
            "SYSTEMD_REQUIRED" to listOf("Ubuntu 22.04 и 24.04 LTS", "systemd", "amd64 или arm64"),
        )
        // Retain the actual secret buffer to verify erasure, beyond the UI reset signal.
        val credentialsField = InstallerViewModel::class.java.getDeclaredField("credentials").apply { isAccessible = true }
        for ((code, expectedGuidance) in guidance) {
            val repo = Fake().apply { planFailure = code }
            val model = setupModel(repo)
            val retained = credentialsField.get(model) as SshCredentials.Password
            val resetBeforeFailure = model.state.value.credentialReset
            runCurrent()

            val rejected = model.state.value
            assertEquals(code, rejected.errorCode)
            assertEquals(InstallScreen.ACCESS, rejected.screen)
            assertNull(rejected.plan); assertNull(rejected.ticket); assertNull(rejected.pending); assertNull(rejected.status)
            assertTrue(rejected.needsAccess); assertFalse(rejected.busy); assertFalse(rejected.observing); assertFalse(rejected.keyLoaded)
            assertEquals(resetBeforeFailure + 1, rejected.credentialReset)
            assertNull(credentialsField.get(model))
            assertArrayEquals(ByteArray(retained.password.size), retained.password)
            assertEquals(1, repo.captured.size)
            assertTrue(repo.captured.all { it.password.all { byte -> byte == 0.toByte() } })
            expectedGuidance.forEach { assertTrue("$code should explain $it", rejected.error.orEmpty().contains(it)) }

            model.apply(true, true, true, adminPassword = adminPassword); runCurrent()
            assertEquals(0, repo.applyCount); assertNull(repo.saved); assertTrue(repo.mutations.isEmpty()); assertTrue(repo.controls.isEmpty())

            repo.planFailure = null
            model.authenticate(options, "retry-only", false); runCurrent()
            assertEquals(InstallScreen.PLAN, model.state.value.screen)
            assertFalse(model.state.value.needsAccess); assertNull(model.state.value.error)
            assertEquals(0, repo.applyCount)
            model.detach()
        }
    }
    @Test fun transientPlanFailuresRetainAccessForRetryWithoutAnotherPassword() = runTest(dispatcher) {
        for (failure in listOf<Exception>(SshFailure(SshFailureKind.NETWORK, "Временная ошибка сети"),
            SshFailure(SshFailureKind.TIMEOUT, "Таймаут"), InstallFailure("PREBUILT_SERVICE_UNAVAILABLE"))) {
            val original = "test-only".toByteArray()
            val repo = Fake().apply { planException = failure }
            val model = InstallerViewModel(repo)
            model.start(endpoint, options.domain, verified(bytes = original)); runCurrent()
            model.authenticate(options, "", false); runCurrent()
            assertFalse(model.state.value.needsAccess); assertEquals(InstallScreen.ACCESS, model.state.value.screen)
            assertTrue(original.any { it != 0.toByte() })
            assertTrue(repo.captured.all { it.password.all { byte -> byte == 0.toByte() } })
            if (failure is InstallFailure) assertTrue(model.state.value.error.orEmpty().contains("GitHub временно недоступен"))
            repo.planException = null
            model.authenticate(options, "", false); runCurrent()
            assertEquals(2, repo.planCalls); assertFalse(model.state.value.needsAccess)
            assertEquals(InstallScreen.PLAN, model.state.value.screen)
            model.detach(); assertTrue(original.all { it == 0.toByte() })
        }
    }

    @Test fun rejectedHostKeyOrAuthenticationCannotKeepInstallerCredentials() = runTest(dispatcher) {
        for (kind in listOf(SshFailureKind.AUTH, SshFailureKind.HOST_KEY_CHANGED, SshFailureKind.UNTRUSTED_HOST)) {
            val original = "test-only".toByteArray(); val repo = Fake().apply { planException = SshFailure(kind, "Доступ отклонён") }
            val model = InstallerViewModel(repo)
            model.start(endpoint, options.domain, verified(bytes = original)); runCurrent()
            model.authenticate(options, "", false); runCurrent()
            assertTrue(model.state.value.needsAccess); assertTrue(original.all { it == 0.toByte() })
            model.authenticate(options, "", false); runCurrent(); assertEquals(1, repo.planCalls)
            model.detach()
        }
    }

    @Test fun activeInstallKeepsAccessBeyondHandoffDeadline() = runTest(dispatcher) {
        val original = "test-only".toByteArray(); val repo = Fake(); val model = InstallerViewModel(repo)
        model.start(endpoint, options.domain, verified(bytes = original)); runCurrent()
        model.authenticate(options, "", false); runCurrent(); model.apply(true, true, true, adminPassword = adminPassword); runCurrent()
        advanceTimeBy(VerifiedInstallationAccess.TTL_MILLIS * 2); runCurrent()
        assertFalse(model.state.value.needsAccess); assertTrue(original.any { it != 0.toByte() })
        model.reconnect(); runCurrent()
        assertEquals("status", repo.lastControl); assertEquals(1, repo.applyCount)
        model.detach(); assertTrue(original.all { it == 0.toByte() })
    }

    @Test fun ticketPersistedBeforeApplyAndLostResponseDoesNotRetryAutomatically() = runTest(dispatcher) {
        val repo=Fake().apply { loseApply=true };val model=setupModel(repo);runCurrent()
        model.apply(true,true,true, adminPassword = adminPassword);runCurrent()
        assertEquals(listOf("remember","apply"),repo.mutations);assertNotNull(model.state.value.pending)
        assertFalse(model.state.value.needsAccess);assertNull(model.state.value.status)
        assertTrue(repo.captured.all { it.password.all { byte -> byte==0.toByte() } })
        advanceTimeBy(9_000); runCurrent(); assertTrue(repo.controls.isEmpty())
        model.reconnect();runCurrent()
        assertEquals(1,repo.applyCount);assertEquals("status",repo.lastControl);model.detach()
    }
    @Test fun detachDoesNotCancelRemoteJob() = runTest(dispatcher) {
        val repo=Fake();val model=setupModel(repo);runCurrent();model.apply(true,true,true, adminPassword = adminPassword);runCurrent()
        model.detach();runCurrent();assertNull(repo.lastControl);assertNotNull(model.state.value.pending);assertFalse(model.state.value.active)
    }
    @Test fun explicitCancelUsesDurableRemoteSignal() = runTest(dispatcher) {
        val repo=Fake();val model=setupModel(repo);runCurrent();model.apply(true,true,true, adminPassword = adminPassword);runCurrent()
        model.control("cancel");runCurrent();assertEquals("cancel",repo.lastControl);assertEquals("cancel_requested",model.state.value.status!!.state);model.detach()
    }
    @Test fun reconnectToRecoveryDoesNotResumeWithoutUserAction() = runTest(dispatcher) {
        val repo=Fake().apply { saved=InstallTicket(endpoint,plan,"6f0f7f66-ea40-406e-a582-98bb9df557ca"); remoteState="needs_recovery" }
        val model=InstallerViewModel(repo);runCurrent();model.reconnect();model.authenticate(options,"test-only",false);runCurrent()
        assertEquals("status",repo.lastControl);assertEquals(0,repo.applyCount);assertFalse(model.state.value.needsAccess)
        model.control("resume");runCurrent();assertEquals("resume",repo.lastControl);model.detach()
    }
    @Test fun missingJobAllowsOnlyExplicitSameIdRetry() = runTest(dispatcher) {
        val repo=Fake().apply { saved=InstallTicket(endpoint,plan,"6f0f7f66-ea40-406e-a582-98bb9df557ca");missing=true }
        val model=InstallerViewModel(repo);runCurrent();model.reconnect();model.authenticate(options,"test-only",false);runCurrent()
        assertEquals(0,repo.applyCount);assertEquals("STATE_UNAVAILABLE",model.state.value.errorCode);assertFalse(model.state.value.needsAccess)
        val before = repo.saved!!.jobId
        model.apply(true, true, true, adminPassword = adminPassword); runCurrent()
        assertEquals(1, repo.applyCount)
        assertEquals(before, repo.saved!!.jobId)
        model.detach()
    }
    @Test fun expiredPlanCanBeRefreshedWithoutCreatingAJob() = runTest(dispatcher) {
        val repo=Fake().apply { expired=true };val model=setupModel(repo);runCurrent()
        model.apply(true,true,true, adminPassword = adminPassword);runCurrent();assertEquals(0,repo.applyCount);assertTrue(model.state.value.needsAccess)
        model.reconnect();runCurrent();assertEquals(InstallScreen.ACCESS,model.state.value.screen);assertNull(model.state.value.plan);model.detach()
    }
    @Test fun expiredUnsentTicketReconcilesReadOnlyBeforeNewConfirmation() = runTest(dispatcher) {
        val repo=Fake().apply { saved=InstallTicket(endpoint,plan.copy(expiresAt=0),"6f0f7f66-ea40-406e-a582-98bb9df557ca");missing=true }
        val model=InstallerViewModel(repo);runCurrent();model.reconnect();model.authenticate(options,"test-only",false);runCurrent()
        model.refreshMissingPlan();runCurrent()
        assertEquals(0,repo.applyCount);assertNull(repo.saved);assertNull(model.state.value.pending)
        assertEquals(InstallScreen.PLAN,model.state.value.screen);assertFalse(model.state.value.needsAccess);model.detach()
    }
    @Test fun backgroundObservationStopsFor120SecondsAndResumesWithoutRemoteCancellation() = runTest(dispatcher) {
        val repo=Fake();val model=setupModel(repo);runCurrent()
        model.apply(true,true,true, adminPassword = adminPassword);runCurrent()
        model.foreground(false);runCurrent()
        assertEquals(0,repo.statusCalls)
        advanceTimeBy(120_000);runCurrent()
        assertEquals(0,repo.statusCalls)
        assertFalse(model.state.value.observing)
        assertNotNull(model.state.value.pending)
        assertFalse(model.state.value.needsAccess)
        model.foreground(true);runCurrent()
        advanceTimeBy(120_000);runCurrent()
        assertEquals(40,repo.statusCalls)
        assertEquals(1,repo.applyCount)
        assertTrue(repo.controls.all { it=="status" })
        model.detach()
    }
    @Test fun repeatedForegroundCallbacksKeepExactlyOneObservationLoop() = runTest(dispatcher) {
        val repo=Fake();val model=setupModel(repo);runCurrent();model.apply(true,true,true, adminPassword = adminPassword);runCurrent()
        repeat(10) { model.foreground(true) }
        advanceTimeBy(30_000);runCurrent()
        assertEquals(10,repo.statusCalls)
        repeat(3) {
            model.foreground(false);runCurrent();model.foreground(true);model.foreground(true);runCurrent()
            advanceTimeBy(3_000);runCurrent()
        }
        assertEquals(13,repo.statusCalls)
        assertFalse(model.state.value.needsAccess)
        model.detach()
    }
    @Test fun applyFinishingInBackgroundRetainsTicketAndWaitsForForegroundToObserve() = runTest(dispatcher) {
        val gate=CompletableDeferred<Unit>();val repo=Fake().apply { applyGate=gate }
        val model=setupModel(repo);runCurrent();model.apply(true,true,true, adminPassword = adminPassword);runCurrent()
        assertTrue(model.state.value.busy);assertNotNull(model.state.value.pending)
        model.foreground(false);gate.complete(Unit);runCurrent()
        assertFalse(model.state.value.busy);assertFalse(model.state.value.observing)
        advanceTimeBy(120_000);runCurrent();assertEquals(0,repo.statusCalls)
        model.foreground(true);advanceTimeBy(3_000);runCurrent()
        assertEquals(1,repo.statusCalls);assertEquals(1,repo.applyCount);model.detach()
    }
    @Test fun lateCancelledObserverCannotOverwriteStatusOrClearReplacementLoop() = runTest(dispatcher) {
        val gate=CompletableDeferred<Unit>();val repo=Fake();val model=setupModel(repo);runCurrent();model.apply(true,true,true, adminPassword = adminPassword);runCurrent()
        repo.remoteState="completed";repo.statusGate=gate;repo.ignoreStatusCancellation=true
        advanceTimeBy(3_000);runCurrent();assertEquals(1,repo.statusCalls)
        model.foreground(false);runCurrent()
        repo.statusGate=null;repo.remoteState="running";repo.ignoreStatusCancellation=false
        model.foreground(true);advanceTimeBy(3_000);runCurrent();assertEquals(2,repo.statusCalls)
        gate.complete(Unit);runCurrent()
        assertEquals("running",model.state.value.status!!.state)
        assertTrue(model.state.value.observing);assertFalse(model.state.value.needsAccess)
        advanceTimeBy(6_000);runCurrent();assertEquals(4,repo.statusCalls)
        assertTrue(repo.captured.all { it.password.all { byte -> byte==0.toByte() } })
        model.detach()
    }
    @Test fun terminalStatusDoesNotRestartObservationOnForeground() = runTest(dispatcher) {
        val repo=Fake();val model=setupModel(repo);runCurrent();model.apply(true,true,true, adminPassword = adminPassword);runCurrent()
        repo.remoteState="completed";advanceTimeBy(3_000);runCurrent()
        assertTrue(model.state.value.needsAccess);assertFalse(model.state.value.observing)
        model.foreground(false);model.foreground(true);advanceTimeBy(120_000);runCurrent()
        assertEquals(1,repo.statusCalls);model.detach()
    }
    @Test fun pendingReadIsNotRepeatedWhenWizardStateChangesDuringStorageRead() = runTest(dispatcher) {
        val gate = CompletableDeferred<Unit>()
        val repo = Fake().apply { pendingGate = gate }
        val model = InstallerViewModel(repo)
        try {
            runCurrent()
            model.start(endpoint, options.domain, verified())
            model.authenticate(options, "", false)
            runCurrent()
            gate.complete(Unit)
            runCurrent()
            assertEquals(1, repo.pendingCalls)
            assertEquals(1, repo.planCalls)
        } finally { model.detach() }
    }

    @Test fun unreadablePendingTicketBlocksNewPlanUntilStorageRecovers() = runTest(dispatcher) {
        val ticket = InstallTicket(endpoint, plan, "6f0f7f66-ea40-406e-a582-98bb9df557ca")
        val repo = Fake().apply { saved = ticket; pendingUnavailable = true }
        val model = InstallerViewModel(repo)
        try {
            runCurrent()
            model.start(endpoint, options.domain, verified())
            model.authenticate(options, "", false)
            runCurrent()
            assertEquals(0, repo.planCalls)
            assertNull(model.state.value.plan)
            assertNotNull(model.state.value.error)
            assertEquals(InstallScreen.ACCESS, model.state.value.screen)
            assertTrue(repo.controls.isEmpty())
            repo.pendingUnavailable = false
            model.authenticate(options, "", false)
            runCurrent()
            assertEquals(ticket, model.state.value.ticket)
            assertEquals(listOf("status"), repo.controls)
            assertEquals(0, repo.planCalls)
            assertTrue(repo.mutations.isEmpty())
        } finally { model.detach() }
    }

    @Test fun cancelledStatusFailureCannotChangeReplacementAccess() = runTest(dispatcher) {
        val gate = CompletableDeferred<Unit>()
        val repo = Fake().apply {
            saved = InstallTicket(endpoint, plan, "6f0f7f66-ea40-406e-a582-98bb9df557ca")
            statusGate = gate
            ignoreStatusCancellation = true
            missing = true
        }
        val model = InstallerViewModel(repo)
        try {
            runCurrent()
            model.start(endpoint, options.domain, verified())
            runCurrent()
            assertEquals(1, repo.statusCalls)
            model.detach()
            model.reconnect()
            val replacement = model.state.value
            gate.complete(Unit)
            runCurrent()
            assertEquals(replacement, model.state.value)
            assertTrue(model.state.value.needsAccess)
        } finally { model.detach() }
    }

    @Test fun reconnectAfterTerminalFailureAllowsExplicitResumeWithoutRepeatingApply() = runTest(dispatcher) {
        for (outcome in listOf("cancelled", "failed")) {
            val repo = Fake().apply { remoteState = outcome }
            val model = setupModel(repo)
            try {
                runCurrent()
                model.apply(true, true, true, adminPassword = adminPassword)
                runCurrent()
                assertTrue(model.state.value.needsAccess)
                val ticket = repo.saved
                model.reconnect()
                model.authenticate(options, "retry-only", false)
                runCurrent()
                assertEquals(listOf("status"), repo.controls)
                assertFalse(outcome, model.state.value.needsAccess)
                assertFalse(model.state.value.observing)
                repo.remoteState = "running"
                model.control("resume")
                runCurrent()
                assertEquals(listOf("status", "resume"), repo.controls)
                assertEquals(ticket, model.state.value.ticket)
                assertEquals(1, repo.applyCount)
                assertTrue(model.state.value.observing)
            } finally { model.detach() }
        }
    }

    @Test fun staleApplyAfterRunningStatusCannotRepeatRemoteMutation() = runTest(dispatcher) {
        val repo = Fake()
        val model = setupModel(repo)
        try {
            runCurrent()
            repeat(2) {
                model.apply(true, true, true, adminPassword = adminPassword)
                runCurrent()
            }
            assertEquals(listOf("remember", "apply"), repo.mutations)
            assertTrue(model.state.value.observing)
        } finally { model.detach() }
    }

    @Test fun idlePlanExpiresWithoutStartingAnInstallation() = runTest(dispatcher) {
        val original = "test-only".toByteArray()
        val repo = Fake()
        val model = InstallerViewModel(repo)
        try {
            model.start(endpoint, options.domain, verified(bytes = original))
            model.authenticate(options, "", false)
            runCurrent()
            assertEquals(InstallScreen.PLAN, model.state.value.screen)
            advanceTimeBy(VerifiedInstallationAccess.TTL_MILLIS)
            runCurrent()
            assertTrue(model.state.value.needsAccess)
            assertTrue(original.all { it == 0.toByte() })
            model.apply(true, true, true, adminPassword = adminPassword)
            runCurrent()
            assertTrue(repo.mutations.isEmpty())
        } finally { model.detach() }
    }

    private inner class Fake : SshInstallerRepository {
        var substitutedDomain: String? = null
        var saved:InstallTicket?=null;var applyCount=0;var statusCalls=0;var loseApply=false;var missing=false;var expired=false;var lastControl:String?=null;var remoteState="running"
        var statusGate:CompletableDeferred<Unit>?=null;var applyGate:CompletableDeferred<Unit>?=null;var ignoreStatusCancellation=false;var planFailure:String?=null
        var planException:Exception?=null
        var smtpBuffer:ByteArray?=null;var smtpReceived:String?=null
        var adminBuffer:ByteArray?=null;var adminReceived:String?=null
        var planGate:CompletableDeferred<Unit>?=null;var pendingGate:CompletableDeferred<Unit>?=null;var ignorePlanCancellation=false;var planCalls=0
        val mutations=mutableListOf<String>();val captured=mutableListOf<SshCredentials.Password>();val controls=mutableListOf<String>()
        val allCaptured=mutableListOf<SshCredentials>()
        val hostKeys=mutableListOf<SshHostKey?>()
        val plannedOptions=mutableListOf<InstallOptions>()
        private fun destroy(credentials:SshCredentials) { allCaptured+=credentials;if(credentials is SshCredentials.Password)captured+=credentials;credentials.destroy() }
        private fun status(ticket:InstallTicket,state:String=remoteState)=InstallStatus(ticket.jobId,state,"images",emptyList(),emptyList(),null)
        override suspend fun plan(endpoint:SshEndpoint,credentials:SshCredentials,options:InstallOptions,expectedHostKey:SshHostKey?):InstallPlan {
            planCalls++;hostKeys+=expectedHostKey;plannedOptions+=options
            try {
                planGate?.let { gate -> if(ignorePlanCancellation)withContext(NonCancellable) { gate.await() } else gate.await() }
                planException?.let { throw it }
                substitutedDomain?.let { return plan.copy(options = options.copy(domain = it), httpsPort = 8443) }
                planFailure?.let { throw InstallFailure(it) };return if(expired)plan.copy(expiresAt=0,options=options) else plan.copy(options=options)
            } finally { destroy(credentials) }
        }
        override suspend fun apply(ticket:InstallTicket,credentials:SshCredentials,dockerConsent:Boolean,acmeConsent:Boolean,expectedHostKey:SshHostKey?,smtpPassword:ByteArray?,adminPassword:ByteArray?):InstallStatus {
            smtpBuffer=smtpPassword;smtpReceived=smtpPassword?.toString(Charsets.UTF_8)
            adminBuffer=adminPassword;adminReceived=adminPassword?.toString(Charsets.UTF_8)
            hostKeys+=expectedHostKey;destroy(credentials);applyCount++;mutations+="apply";check(saved==ticket);if(loseApply)throw java.io.IOException();applyGate?.await();return status(ticket)
        }
        override suspend fun control(action:String,ticket:InstallTicket,credentials:SshCredentials,expectedHostKey:SshHostKey?):InstallStatus {
            hostKeys+=expectedHostKey
            lastControl=action;controls+=action;if(action=="status")statusCalls++
            val snapshot=remoteState
            try {
                if(action=="status")statusGate?.let { gate -> if(ignoreStatusCancellation)withContext(NonCancellable) { gate.await() } else gate.await() }
                if(missing)throw InstallFailure("STATE_UNAVAILABLE")
                return status(ticket,if(action=="cancel")"cancel_requested" else snapshot)
            } finally { destroy(credentials) }
        }
        var pendingCalls = 0
        var pendingUnavailable = false
        override suspend fun pending(): InstallTicket? {
            pendingCalls++
            pendingGate?.await()
            if (pendingUnavailable) throw java.io.IOException()
            return saved
        }
        override suspend fun remember(ticket:InstallTicket) { mutations+="remember";saved=ticket }
        override suspend fun forget() { saved=null }
    }
}
