package com.meetspace.app

import android.content.Intent
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.lifecycle.ViewModelProvider
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.PlayerView
import androidx.test.core.app.ActivityScenario
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.StaleObjectException
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.UiObject2
import androidx.test.uiautomator.Until
import com.meetspace.core.model.ThemeMode
import com.meetspace.core.data.RecordingReadException
import java.io.File
import java.util.UUID
import java.util.regex.Pattern
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test

/** Actual app/repository/player and Android document picker; no fake media/player/provider success. */
@androidx.annotation.OptIn(UnstableApi::class)
@SdkSuppress(minSdkVersion = 29)
class LiveRecordingsTest {
    @get:Rule val compose = createEmptyComposeRule()
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val context get() = instrumentation.targetContext
    private val app get() = context.applicationContext as LiveCallApplication
    private val backend get() = app.liveRecordingsBackend
    private val device get() = UiDevice.getInstance(instrumentation)
    private var model: RecordingsViewModel? = null
    private var exportedName: String? = null
    private var exportSaved = false

    @Before fun prepare() {
        assumeTrue("Private stage08 fixture is opt-in", File(context.filesDir, "live-recordings.properties").isFile)
        check(app.repository === backend.primary) { "Restart instrumentation after installing private fixture inputs" }
        device.pressBack(); device.pressHome(); device.setOrientationNatural()
    }
    @After fun cleanup() {
        if (File(context.filesDir, "live-recordings.properties").isFile) {
            onMain { model?.close() }
            runBlocking { backend.finish() }
            app.messagingNotifications.clear()
        }
        exportedName?.let { name ->
            val path = ownExportPath(name)
            device.executeShellCommand("rm -f $path")
            assertFalse("Only this test's exact UUID export must be removed", name in device.executeShellCommand("ls -1 /sdcard/Download").lineSequence().toSet())
        }
        model = null
        device.pressBack(); device.pressHome(); device.setOrientationNatural(); device.unfreezeRotation()
    }

    @Test fun realVideoPlaysSeeksRotatesAndReleases() = runBlocking {
        backend.loginPrimary()
        ActivityScenario.launch<MainActivity>(Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)).use { scenario ->
            val vm = openRecord(scenario)
            detailClick("recording-play-${backend.resource("videoFileId")}")
            await("real MP4 player ready", 45_000) { exists("recording-player-ready") }
            await("real decoded video frame", 20_000) { exists("recording-video-frame") && playerValue(scenario) { it.videoSize.width > 0 && (it.videoDecoderCounters?.renderedOutputBufferCount ?: 0) > 0 } == true }
            screenshot("stage08-live-player.png")
            scenario.onActivity { activity -> playerView(activity.window.decorView)!!.player!!.seekTo(5_000) }
            await("native seek reaches requested position") { (playerValue(scenario) { it.currentPosition } ?: 0) >= 4_800 }
            scenario.onActivity { activity -> playerView(activity.window.decorView)!!.player!!.pause() }
            await("explicit user pause before rotation") { playerValue(scenario) { !it.playWhenReady && !it.isPlaying } == true }
            val pausedPosition = checkNotNull(playerValue(scenario) { it.currentPosition })
            val beforeOrientation = context.resources.configuration.orientation
            rotateDisplay()
            await("recording detail after orientation change") {
                context.resources.configuration.orientation != beforeOrientation && exists("recording-detail")
            }
            // Landscape can put the inline player below the fold. Bring its lazy item back
            // into view without starting playback again or replacing the retained lease.
            compose.onNodeWithTag("recording-detail").performScrollToNode(hasTestTag("recording-player-close"))
            await("real player after orientation change", 45_000) { exists("recording-player-ready") }
            await("video rendered after rotation", 20_000) { exists("recording-video-frame") && playerValue(scenario) { it.videoSize.width > 0 && (it.videoDecoderCounters?.renderedOutputBufferCount ?: 0) > 0 } == true }
            assertTrue("Recreated player retains explicit user pause", playerValue(scenario) { !it.playWhenReady && !it.isPlaying } == true)
            assertTrue("Recreated player retains seek position", playerValue(scenario) { it.currentPosition in 4_800..(pausedPosition + 1_000) } == true)
            var retained = false
            scenario.onActivity { retained = ViewModelProvider(it)[RecordingsViewModel::class.java] === vm }
            assertTrue("Rotation retains the scoped recording ViewModel", retained)
            screenshot("stage08-live-player-landscape.png")
            compose.onNodeWithTag("recording-player-close").performClick()
            await("closed player releases playback capability") { vm.playback.value == null && exists("recording-detail") }
            assertFalse(exists("recording-player-screen"))
            detailClick("recording-play-${backend.resource("videoFileId")}")
            await("player reopened before inbox navigation", 45_000) { exists("recording-player-ready") && vm.playback.value != null }
            val activeAccess = checkNotNull(vm.playback.value).access
            // Exercise the actual Activity entry point without requiring another person's
            // message. The stage07 suite covers the WSS -> OS PendingIntent delivery chain.
            scenario.onActivity { activity ->
                assertNull("This ActivityScenario starts without an action", activity.intent.action)
                activity.startActivity(Intent(activity, MainActivity::class.java).setAction(MessagingNotifications.OPEN_INBOX)
                    .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP))
            }
            await("inbox intent replaces recording overlay") { !vm.state.value.visible && vm.playback.value == null && exists("workspace") && exists("notification-center") }
            scenario.onActivity { assertNull("Handled inbox action must not survive in launch Intent", it.intent.action) }
            assertThrows(RecordingReadException::class.java) { activeAccess.open().close() }
            // Real rotation avoids ActivityScenario's intent-filter bookkeeping: it ignores
            // the transient resume while the delivered inbox action is being consumed.
            val inboxOrientation = context.resources.configuration.orientation
            rotateDisplay()
            await("workspace restored after consumed inbox action") {
                context.resources.configuration.orientation != inboxOrientation && exists("workspace")
            }
            assertFalse("Recreation must not replay an already consumed inbox event", exists("notification-center"))
            evidence("video", "realMp4=true;nativeDecoderFrames=true;seek=true;rotation=true;pausedPositionRetained=true;closedCapability=true;inboxIntentClosesPlayer=true;consumedIntentNotReplayed=true")
        }
    }

    @Test fun realHistoricalMaterialsPaginateAndSettingsReflectActualState() = runBlocking {
        backend.loginPrimary()
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            val vm = openRecord(scenario)
            val capabilities = checkNotNull(backend.primary.state.value.session).capabilities
            assertEquals(capabilities, vm.state.value.capabilities)
            if (capabilities.transcription && capabilities.aiSummary) {
                checkVisibleMaterials(vm)
            } else {
                // The stock stage08 server advertises neither feature. Its archived material
                // remains readable via the real API, but the UI must respect the capability flags.
                assertFalse(capabilities.transcription)
                assertFalse(capabilities.aiSummary)
                compose.onNodeWithTag("recording-detail").performScrollToNode(hasTestTag("recording-play-${backend.resource("videoFileId")}"))
                for (tag in listOf("recording-tab-transcript", "recording-tab-summary", "recording-load-transcript", "recording-load-summary")) {
                    compose.onNodeWithTag(tag).assertDoesNotExist()
                }
                checkArchivedMaterials()
            }
            assertTrue(vm.state.value.detail.data!!.files.none { it.id == backend.resource("debugFileId") })
            compose.onNodeWithTag("recordings-back").performClick()
            await("back to actual workspace") { exists("tab-profile") }
            compose.onNodeWithTag("tab-profile").performClick()
            profileSection("profile-appearance")
            compose.onNodeWithTag("theme-dark").performScrollTo().performClick()
            await("actual dark preference stored") { backend.primary.state.value.theme == ThemeMode.DARK }
            profileSection("profile-notifications")
            await("actual notification preferences loaded") { exists("account-notification-form") }
            val prefs = app.messagingRepository.notificationPreferences()
            for ((key, enabled) in mapOf("invitation" to prefs.invitation, "reminder" to prefs.reminder,
                "recording" to prefs.recording, "email" to prefs.email)) {
                val toggle = compose.onNodeWithTag("notification-pref-$key").performScrollTo().assertIsDisplayed().assertIsEnabled()
                if (enabled) toggle.assertIsOn() else toggle.assertIsOff()
            }
            compose.onNodeWithTag("account-notification-push").assertDoesNotExist()
            compose.onNodeWithTag("account-notification-save").performScrollTo().assertIsNotEnabled()
            screenshot("stage08-live-settings-dark.png")
            profileMenu()
            compose.onNodeWithTag("profile-about").performScrollTo().performClick()
            compose.onNodeWithText("MeetSpace ${BuildConfig.VERSION_NAME}").assertIsDisplayed()
            compose.onNodeWithText("Профиль, встречи, сообщения и материалы находятся на выбранном сервере команды. Правила хранения и удаления определяет его администратор.").assertIsDisplayed()
            compose.onNodeWithText("Готово").performClick()
            profileSection("profile-appearance")
            compose.onNodeWithTag("theme-light").performScrollTo().performClick()
            await("actual light preference stored") { backend.primary.state.value.theme == ThemeMode.LIGHT }
            profileMenu()
            compose.onNodeWithTag("profile-about").performScrollTo().assertTextContains(BuildConfig.VERSION_NAME, substring = true)
            screenshot("stage08-live-settings-light.png")
            evidence("materials", "historicalReadyWithProviderDisabled=true;materialsUi=${capabilities.transcription};actualNotificationPreferences=true;segments=205;uniquePages=true;summary=true;debugArtifactHidden=true;actualThemePreferences=true;privacyDialog=true")
        }
    }

    private fun checkVisibleMaterials(vm: RecordingsViewModel) {
        detailClick("recording-load-transcript")
        await("historical transcript loads even with disabled provider") { vm.state.value.segments.data?.items?.size == 100 && !vm.state.value.segments.loading }
        assertFalse(vm.state.value.transcript.data!!.enabled)
        assertEquals("ready", vm.state.value.transcript.data!!.item!!.status)
        val firstId = vm.state.value.segments.data!!.items.first().id
        compose.onNodeWithTag("recording-detail").performScrollToNode(hasTestTag("recording-segment-$firstId"))
        compose.onNodeWithTag("recording-segment-$firstId").assertIsDisplayed()
        screenshot("stage08-live-transcript.png")
        detailClick("recording-segments-more")
        await("second real segment page appended") { vm.state.value.segments.data?.items?.size == 200 && !vm.state.value.segments.loading }
        detailClick("recording-segments-more")
        await("last real segment page appended") { vm.state.value.segments.data?.items?.size == backend.resource("segmentCount").toInt() && !vm.state.value.segments.loading }
        assertNull(vm.state.value.segments.data!!.nextOffset)
        assertEquals(205, vm.state.value.segments.data!!.items.map { it.id }.toSet().size)
        detailClick("recording-tab-summary")
        await("actual historical summary ready") { vm.state.value.summary.data?.item?.status == "ready" }
        assertFalse(vm.state.value.summary.data!!.enabled)
        compose.onNodeWithTag("recording-detail").performScrollToNode(hasTestTag("recording-summary"))
        compose.onNodeWithTag("recording-summary").assertIsDisplayed()
        screenshot("stage08-live-summary.png")
    }

    private suspend fun checkArchivedMaterials() {
        val repository = backend.primary.liveRecordings
        val cid = backend.resource("conferenceId")
        val rid = backend.resource("recordingId")
        val transcript = repository.recordingTranscript(cid, rid)
        assertFalse(transcript.enabled)
        assertEquals("ready", transcript.item?.status)
        assertEquals(backend.resource("transcriptId"), transcript.item?.id)
        val unique = mutableSetOf<String>()
        for (offset in listOf(0, 100, 200)) {
            val page = repository.recordingSegments(cid, rid, offset, 100)
            assertEquals(205L, page.total)
            assertEquals(minOf(100, 205 - offset), page.items.size)
            assertEquals(if (offset == 200) null else offset + 100, page.nextOffset)
            for (segment in page.items) {
                assertEquals(transcript.item?.id, segment.transcriptId)
                assertTrue(unique.add(segment.id))
            }
        }
        assertEquals(backend.resource("segmentCount").toInt(), unique.size)
        val summary = repository.recordingSummary(cid, rid)
        assertFalse(summary.enabled)
        assertEquals("ready", summary.item?.status)
        assertEquals(backend.resource("summaryId"), summary.item?.id)
        assertFalse(summary.item?.text.isNullOrBlank())
    }

    @Test fun actualSystemCreateDocumentDownloadsVerifiedMp4AndCleansItsFile() = runBlocking {
        backend.loginPrimary()
        val name = "stage08-${UUID.randomUUID()}-export.mp4"
        exportedName = name
        File(context.cacheDir, "stage08-saf-owned-files.txt").writeText("export=$name\n")
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            val vm = openRecord(scenario)
            detailClick("recording-download-${backend.resource("videoFileId")}")
            awaitDocumentsUi(); chooseDownloads()
            val documentPackage = device.currentPackageName
            withFreshDocumentObject("DocumentsUI filename field", {
                device.findObject(By.res("android", "title").clazz("android.widget.EditText"))
                    ?: device.findObjects(By.clazz("android.widget.EditText")).singleOrNull()
            }) { it.text = name }
            screenshot("stage08-live-save-document.png")
            withFreshDocumentObject("DocumentsUI Save button", {
                device.findObject(By.res(documentPackage, "button1")) ?: device.findObject(By.res("android", "button1"))
                    ?: device.findObject(By.text("SAVE")) ?: device.findObject(By.text("СОХРАНИТЬ"))
            }) { assertTrue(it.isEnabled); it.click() }
            await("real verified MP4 download completed", 45_000) { vm.state.value.notice == "Запись сохранена в выбранную папку." && vm.state.value.download == null }
            exportSaved = true
            assertEquals(backend.resource("mediaSha256"), shellExportHash(name))
            screenshot("stage08-live-export-complete.png")
            evidence("download", "systemCreateDocument=true;actualMinioStream=true;sha256Match=true;exactTestExportCleanup=true")
        }
    }

    @Test fun realExistingServerAndUnavailableSshOnboarding() = runBlocking {
        backend.resetPrimaryForOnboarding()
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            lateinit var foundation: FoundationViewModel
            scenario.onActivity { foundation = ViewModelProvider(it)[FoundationViewModel::class.java] }
            await("welcome for actual existing-server path") { exists("welcome-connect") && !foundation.state.value.busy }
            compose.onNodeWithTag("welcome-connect").performScrollTo().performClick()
            compose.onNodeWithTag("server-url").performScrollTo().performTextInput(backend.connectOrigin())
            clickAfterEditor(scenario, "connect-submit")
            await("actual HTTPS server capability check") { exists("login-submit") && !foundation.state.value.busy }
            // Compose action failures can dump TextField semantics. Suppress causes for this
            // small private-input block; do not capture login screenshots or enter raw diagnostics.
            try {
                backend.withPrimaryLoginInput { email, password ->
                    compose.onNodeWithTag("email").performScrollTo().performTextInput(email)
                    compose.onNodeWithTag("password").performScrollTo().performTextInput(password)
                    clickAfterEditor(scenario, "login-submit")
                }
                await("actual UI login completed") { exists("tab-profile") && backend.primary.state.value.session != null && !foundation.state.value.busy }
            } catch (_: Throwable) {
                throw AssertionError("Private test login did not complete; input diagnostics suppressed")
            }
            compose.onNodeWithTag("tab-profile").performClick()
            compose.onNodeWithTag("logout").performScrollTo().performClick()
            compose.onNodeWithTag("logout-confirm").performClick()
            await("actual UI logout completed") { exists("login-submit") && backend.primary.state.value.session == null && !foundation.state.value.busy }
        }
        backend.resetPrimaryForOnboarding()
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            lateinit var foundation: FoundationViewModel
            lateinit var ssh: SshWizardViewModel
            scenario.onActivity {
                foundation = ViewModelProvider(it)[FoundationViewModel::class.java]
                ssh = ViewModelProvider(it)[SshWizardViewModel::class.java]
            }
            await("welcome for actual installer path") { exists("welcome-installer") && !foundation.state.value.busy }
            compose.onNodeWithTag("welcome-installer").performScrollTo().performClick()
            await("actual SSH details form") { exists("ssh-host") }
            // Device-local closed port: a real TCP failure without contacting any external VPS.
            compose.onNodeWithTag("ssh-host").performScrollTo().performTextInput("127.0.0.1")
            compose.onNodeWithTag("ssh-port").performScrollTo().performTextReplacement("1")
            compose.onNodeWithTag("ssh-user").assertDoesNotExist()
            compose.onNodeWithTag("ssh-domain").performScrollTo().performTextInput("meetspace.example.invalid")
            clickAfterEditor(scenario, "ssh-probe")
            await("actual SSH connection failure is actionable", 45_000) { !ssh.state.value.busy && ssh.state.value.request != null && ssh.state.value.error != null }
            assertEquals(SshWizardStep.DETAILS, ssh.state.value.step)
            assertNull(ssh.state.value.identity)
            assertNull(ssh.state.value.report)
            assertEquals("Не удалось подключиться к SSH-серверу. Проверьте адрес, порт и сеть.", ssh.state.value.error)
            compose.onNodeWithTag("ssh-error").performScrollTo().assertIsDisplayed()
            assertFalse(exists("ssh-auth")); assertFalse(exists("ssh-results")); assertFalse(exists("ssh-install"))
            screenshot("stage08-live-ssh-unavailable.png")
            compose.onNodeWithTag("ssh-back").performScrollTo().assertIsDisplayed().performClick()
            await("installer exits safely to welcome") { exists("welcome-connect") }
            evidence("onboarding", "actualHttpsUiLogin=true;actualUiLogout=true;actualLocalSshNetworkFailure=true;actionableError=true;installationAttempted=false")
        }
    }

    private fun rotateDisplay() {
        // The launcher can force its own orientation. Use the foreground app's actual
        // rotation so a previous landscape run cannot turn the next rotation into a no-op.
        if (device.isNaturalOrientation) device.setOrientationLeft() else device.setOrientationNatural()
    }

    private fun openRecord(scenario: ActivityScenario<MainActivity>): RecordingsViewModel {
        await("authenticated workspace") { exists("tab-calls") }
        compose.onNodeWithTag("tab-calls").performClick()
        compose.onNodeWithTag("meeting-recordings").performClick()
        await("real recordings library") { exists("recordings-library") }
        var vm: RecordingsViewModel? = null
        scenario.onActivity { vm = ViewModelProvider(it)[RecordingsViewModel::class.java] }
        val active = checkNotNull(vm); model = active
        fun containsRecord() = active.state.value.library.meetings.any { row ->
            row.meeting.id == backend.resource("conferenceId") && row.recordings.data?.items.orEmpty().any { it.id == backend.resource("recordingId") }
        }
        await("real recording catalogue page loaded") { active.state.value.library.loaded && !active.state.value.library.loading }
        var pages = 0
        while (!containsRecord() && active.state.value.library.hasMore && pages++ < 20) {
            compose.onNodeWithTag("recordings-library").performScrollToNode(hasTestTag("recordings-library-more"))
            compose.onNodeWithTag("recordings-library-more").performClick()
            await("next real recording catalogue page loaded") { !active.state.value.library.loading }
            assertNull("Recording catalogue page must not silently fail", active.state.value.library.error)
        }
        assertTrue("The recording must be discoverable from the common catalogue", containsRecord())
        val row = "recording-row-${backend.resource("recordingId")}";
        compose.onNodeWithTag("recordings-library").performScrollToNode(hasTestTag(row)); compose.onNodeWithTag(row).performClick()
        await("real selected recording detail") { active.state.value.detail.data?.id == backend.resource("recordingId") }
        return active
    }
    private fun profileMenu() { if (exists("account-back")) compose.onNodeWithTag("account-back").performScrollTo().performClick() }
    private fun profileSection(tag: String) { if (!exists(tag)) profileMenu(); compose.onNodeWithTag(tag).performScrollTo().performClick() }
    /** Keep actual pointer clicks, after the real platform IME and layout animation settle. */
    @OptIn(ExperimentalTestApi::class)
    private fun clickAfterEditor(scenario: ActivityScenario<MainActivity>, tag: String) {
        scenario.onActivity { activity ->
            activity.currentFocus?.clearFocus()
            WindowCompat.getInsetsController(activity.window, activity.window.decorView).hide(WindowInsetsCompat.Type.ime())
        }
        fun imeVisible(): Boolean {
            var visible = false
            scenario.onActivity { visible = ViewCompat.getRootWindowInsets(it.window.decorView)?.isVisible(WindowInsetsCompat.Type.ime()) == true }
            return visible
        }
        compose.waitUntil(timeoutMillis = 5_000) { !imeVisible() }
        val target = compose.onNodeWithTag(tag).performScrollTo()
        var bounds: androidx.compose.ui.unit.DpRect? = null
        var stableSince = SystemClock.uptimeMillis()
        compose.waitUntil(timeoutMillis = 5_000) {
            val current = target.getUnclippedBoundsInRoot()
            if (current != bounds || imeVisible()) { bounds = current; stableSince = SystemClock.uptimeMillis() }
            !imeVisible() && SystemClock.uptimeMillis() - stableSince >= 350
        }
        target.assertIsDisplayed().assertIsEnabled().performClick()
    }
    private fun detailClick(tag: String) { compose.onNodeWithTag("recording-detail").performScrollToNode(hasTestTag(tag)); compose.onNodeWithTag(tag).performClick() }
    private fun exists(tag: String) = compose.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty()
    private fun playerView(view: View): PlayerView? = if (view is PlayerView) view else if (view is ViewGroup) (0 until view.childCount).firstNotNullOfOrNull { playerView(view.getChildAt(it)) } else null
    private fun <T> playerValue(scenario: ActivityScenario<MainActivity>, operation: (ExoPlayer) -> T): T? {
        var value: T? = null
        scenario.onActivity { activity -> (playerView(activity.window.decorView)?.player as? ExoPlayer)?.let { value = operation(it) } }
        return value
    }
    private fun ownExportPath(name: String): String {
        require(name == exportedName && Regex("stage08-[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}-export\\.mp4").matches(name))
        return "/sdcard/Download/$name"
    }
    private fun shellExportHash(name: String): String {
        check(exportSaved)
        val path = ownExportPath(name)
        val output = device.executeShellCommand("sha256sum $path").trim()
        return Regex("^([0-9a-fA-F]{64})\\s+${Regex.escape(path)}$").matchEntire(output)?.groupValues?.get(1)?.lowercase()
            ?: error("Could not hash the test's exact CreateDocument export")
    }
    private fun awaitDocumentsUi() {
        // Either implementation may cold-start after the first half of the wait budget.
        val picker = By.pkg(Pattern.compile("""com\.(?:google\.)?android\.documentsui"""))
        assertTrue("System document picker must be foreground", device.wait(Until.hasObject(picker), 16_000))
        device.waitForIdle()
    }
    private fun chooseDownloads() {
        val pkg = device.currentPackageName; check(pkg in setOf("com.google.android.documentsui", "com.android.documentsui"))
        val downloads = By.text(Pattern.compile("Downloads|Загрузки")).hasAncestor(By.res(pkg, "roots_list"))
        if (!device.hasObject(downloads)) withFreshDocumentObject("DocumentsUI roots drawer", {
            device.findObject(By.desc("Show roots")) ?: device.findObject(By.desc("Открыть панель навигации")) ?: device.findObject(By.desc("Показать корни"))
        }) { it.click() }
        withFreshDocumentObject("Downloads entry", { device.wait(Until.findObject(downloads), 3_000) }) { it.click() }
        device.waitForIdle()
    }
    private fun withFreshDocumentObject(label: String, find: () -> UiObject2?, action: (UiObject2) -> Unit) {
        var stale: StaleObjectException? = null
        repeat(3) { device.waitForIdle(1_500); try { find()?.let { action(it); return } } catch (e: StaleObjectException) { stale = e } }
        throw AssertionError("$label absent after three fresh lookups", stale)
    }
    private fun await(label: String, timeout: Long = 30_000, predicate: () -> Boolean) { File(context.cacheDir, "stage08-progress.txt").writeText("step=$label"); compose.waitUntil(timeoutMillis = timeout, condition = predicate) }
    private fun onMain(block: () -> Unit) { instrumentation.runOnMainSync(block) }
    private fun screenshot(name: String) { assertTrue(device.takeScreenshot(File(context.cacheDir, name))) }
    private fun evidence(section: String, safe: String) { File(context.cacheDir, "stage08-live-evidence.txt").appendText("$section:$safe\n") }
}
