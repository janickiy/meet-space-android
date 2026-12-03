package com.meetspace.app

import android.graphics.Bitmap
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.test.platform.app.InstrumentationRegistry
import com.meetspace.app.ui.*
import com.meetspace.core.designsystem.MeetSpaceTheme
import com.meetspace.core.model.*
import java.io.File
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

@OptIn(ExperimentalTestApi::class)
class AccountNotificationSettingsTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val initial = AppSettingsUiState("test", 0, true, false, false, false, false)
    private val original = NotificationPreferences(summary = false, email = true, push = true)

    @Test fun currentApiPreferencesRenderAndSaveWithoutInventingALegacyFlag() {
        val current = NotificationPreferences(email = true, push = true)
        var state by mutableStateOf(MessagingUiState(notificationPreferences = MessagingLoad(current)))
        var saved: NotificationPreferences? = null
        compose.setContent { Frame { AccountNotificationPanel(state, MessagingActions(saveNotificationPreferences = { prefs, done ->
            saved = prefs; state = state.copy(notificationPreferences = MessagingLoad(prefs)); done()
        }), initial, AppSettingsActions(), false) } }
        compose.onNodeWithText("Ответ сервера не соответствует API MeetSpace.").assertDoesNotExist()
        compose.onNodeWithTag("account-notification-form").assertExists()
        for (kind in listOf("invitation", "reminder", "recording")) {
            compose.onNodeWithTag("notification-pref-$kind").performScrollTo().assertIsOn().performClick()
        }
        compose.onNodeWithTag("account-notification-save").performScrollTo().performClick()
        compose.runOnIdle {
            assertEquals(current.copy(invitation = false, reminder = false, recording = false), saved)
            assertNull(checkNotNull(saved).summary)
        }
        compose.onNodeWithTag("account-notification-saved").assertIsDisplayed()
    }

    @Test fun soundOnlyDraftIsSavedExplicitlyWithoutANetworkMutation() {
        var settings by mutableStateOf(initial); var requests = 0; var saves = 0
        compose.setContent { Frame(Modifier.size(320.dp, 400.dp)) { AccountNotificationPanel(MessagingUiState(notificationPreferences = MessagingLoad(original)),
            MessagingActions(saveNotificationPreferences = { _, _ -> requests++ }), settings,
            AppSettingsActions(updateNotificationSound = { saves++; settings = settings.copy(notificationSoundEnabled = it) }), false) } }
        compose.onNodeWithTag("account-notification-save").performScrollTo().assertIsNotEnabled()
        compose.onNodeWithTag("account-sound-enabled").performScrollTo().assertIsOn().performClick().assertIsOff()
        compose.runOnIdle { assertEquals(0, saves); assertTrue(settings.notificationSoundEnabled) }
        compose.onNodeWithTag("account-test-notification").performScrollTo().assertIsNotEnabled()
        compose.onNodeWithTag("account-notification-save").performScrollTo().performClick()
        compose.runOnIdle { assertEquals(1, saves); assertEquals(0, requests); assertFalse(settings.notificationSoundEnabled) }
        compose.onNodeWithTag("account-notification-save").assertIsNotEnabled()
        compose.onNodeWithTag("account-notification-saved").assertIsDisplayed()
    }

    @Test fun combinedDraftRetainsHiddenPreferencesAndWaitsForTheServerBeforeSavingSound() {
        var settings by mutableStateOf(initial)
        var state by mutableStateOf(MessagingUiState(notificationPreferences = MessagingLoad(original)))
        var request: NotificationPreferences? = null; var confirmed: (() -> Unit)? = null; var soundSaves = 0
        compose.setContent { Frame { AccountNotificationPanel(state, MessagingActions(saveNotificationPreferences = { prefs, done ->
            request = prefs; confirmed = done; state = state.copy(busy = true)
        }), settings, AppSettingsActions(updateNotificationSound = { soundSaves++; settings = settings.copy(notificationSoundEnabled = it) }), false) } }
        compose.onNodeWithTag("notification-pref-invitation").performScrollTo().performClick()
        compose.onNodeWithTag("notification-pref-email").performScrollTo().performClick()
        compose.onNodeWithTag("account-sound-enabled").performScrollTo().performClick()
        compose.onNodeWithTag("account-notification-save").performScrollTo().performClick().assertIsNotEnabled()
        compose.runOnIdle {
            assertEquals(original.copy(invitation = false, email = false), request)
            assertEquals(0, soundSaves)
            state = state.copy(busy = false, notificationPreferences = MessagingLoad(checkNotNull(request)))
            checkNotNull(confirmed).invoke()
        }
        compose.onNodeWithTag("account-notification-save").assertIsNotEnabled()
        compose.onNodeWithTag("account-notification-saved").assertIsDisplayed()
        compose.runOnIdle { assertEquals(1, soundSaves); assertFalse(settings.notificationSoundEnabled) }
    }

    @Test fun failedSaveKeepsDraftsAndLocalOnlyRetryClearsTheOldError() {
        var state by mutableStateOf(MessagingUiState(notificationPreferences = MessagingLoad(original)))
        var settings by mutableStateOf(initial)
        var soundSaves = 0
        compose.setContent { Frame { AccountNotificationPanel(state, MessagingActions(saveNotificationPreferences = { _, _ ->
            state = state.copy(error = "Нет связи")
        }, clearMessage = { state = state.copy(error = null) }), settings,
            AppSettingsActions(updateNotificationSound = { soundSaves++; settings = settings.copy(notificationSoundEnabled = it) }), false) } }
        compose.onNodeWithTag("notification-pref-reminder").performScrollTo().performClick()
        compose.onNodeWithTag("account-sound-enabled").performScrollTo().performClick()
        compose.onNodeWithTag("account-notification-save").performScrollTo().performClick().assertIsEnabled()
        compose.onNodeWithTag("account-notification-error").performScrollTo().assertTextEquals("Нет связи")
        compose.onNodeWithTag("account-notification-saved").assertDoesNotExist()
        compose.onNodeWithTag("notification-pref-reminder").assertIsOff()
        compose.onNodeWithTag("account-sound-enabled").assertIsOff()
        compose.runOnIdle { assertEquals(0, soundSaves) }
        compose.onNodeWithTag("notification-pref-reminder").performScrollTo().performClick()
        compose.onNodeWithTag("account-notification-save").performScrollTo().performClick()
        compose.onNodeWithTag("account-notification-error").assertDoesNotExist()
        compose.onNodeWithTag("account-notification-saved").assertIsDisplayed()
        compose.runOnIdle { assertEquals(1, soundSaves); assertFalse(settings.notificationSoundEnabled) }
    }

    @Test fun accountSwitchDiscardsThePreviousAccountsUnsavedSoundAndEventDrafts() {
        fun repository(id: String) = RepositoryState(profiles = listOf(ServerProfile(id, "https://fixture.invalid", id)), selectedProfileId = id,
            session = AccountSession(User(id, "$id@example.test", id), Capabilities(), true))
        var account by mutableStateOf(repository("one"))
        compose.setContent { MeetSpaceTheme { ProfileWorkspace(account, MeetingsUiState(), MeetingsActions(), initial, AppSettingsActions(),
            onTheme = {}, onLogout = {}, onServers = {}, onFolders = {}, initialSection = "notifications",
            messaging = MessagingUiState(notificationPreferences = MessagingLoad(original))) } }
        compose.onNodeWithTag("notification-pref-recording").performScrollTo().performClick()
        compose.onNodeWithTag("account-sound-enabled").performScrollTo().performClick()
        compose.runOnIdle { account = repository("two") }
        compose.onNodeWithTag("notification-pref-recording").assertIsOn()
        compose.onNodeWithTag("account-sound-enabled").assertIsOn()
        compose.onNodeWithTag("account-notification-save").performScrollTo().assertIsNotEnabled()
    }

    @Test fun switchHeightRoundsTheWholeRowAtFractionalDensity() {
        val density = Density(1.4f)
        compose.setContent {
            CompositionLocalProvider(LocalDensity provides density) {
                MeetSpaceTheme {
                    Column {
                        NotificationSwitch("Email", true, true, "default") {}
                        NotificationSwitch("Аудио", false, true, "audio", verticalPadding = 13.dp) {}
                        NotificationSwitch("Видео", false, true, "video", verticalPadding = 0.dp) {}
                    }
                }
            }
        }
        for ((tag, minimum) in listOf("default" to 64.dp, "audio" to 58.dp, "video" to 44.dp)) {
            val height = compose.onNodeWithTag(tag).fetchSemanticsNode().size.height
            assertEquals(tag, with(density) { minimum.roundToPx() }, height)
        }
    }

    @Test fun prototypeLayoutHasExactlyFiveSwitchesAndRemainsReadableOnPhonesTabletsAndLargeFonts() {
        var size by mutableStateOf(DpSize(390.dp, 844.dp)); var dark by mutableStateOf(false); var scale by mutableFloatStateOf(1f)
        compose.setContent { DeviceConfigurationOverride(DeviceConfigurationOverride.ForcedSize(size)) {
            val density = LocalDensity.current
            CompositionLocalProvider(LocalDensity provides Density(density.density, scale)) { MeetSpaceTheme(if (dark) ThemeMode.DARK else ThemeMode.LIGHT) {
                val server = ServerProfile("fixture", "https://fixture.invalid", "user")
                ProfileWorkspace(RepositoryState(profiles = listOf(server), selectedProfileId = server.id,
                    session = AccountSession(User("user", "member@example.test", "Участник"), Capabilities(), true)),
                    MeetingsUiState(), MeetingsActions(), initial, AppSettingsActions(), onTheme = {}, onLogout = {}, onServers = {}, onFolders = {},
                    initialSection = "notifications", messaging = MessagingUiState(notificationPreferences = MessagingLoad(original)))
            } }
        } }
        for ((width, height, textScale) in listOf(Triple(390, 844, 1f), Triple(1194, 834, 1f), Triple(320, 640, 1.5f))) {
            for (night in listOf(false, true)) {
                compose.runOnIdle { size = DpSize(width.dp, height.dp); scale = textScale; dark = night }
                for ((tag, label) in listOf("notification-pref-invitation" to "Приглашения и изменения встреч", "notification-pref-reminder" to "Напоминания о встречах",
                    "notification-pref-recording" to "Готовность записи", "account-sound-enabled" to "Звуковой сигнал", "notification-pref-email" to "Email")) {
                    val row = compose.onNodeWithTag(tag).performScrollTo().assertIsDisplayed()
                    row.assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Switch))
                    assertReadableTextAtActualBounds(compose.onNodeWithText(label, useUnmergedTree = true), label)
                    if (textScale == 1f) row.assertHeightIsAtLeast(64.dp)
                }
                listOf("notification-pref-summary", "account-notification-email", "account-notification-push", "account-ringtone-meter", "settings-notifications").forEach {
                    compose.onNodeWithTag(it).assertDoesNotExist()
                }
                compose.onNodeWithTag("account-notification-save").performScrollTo().assertIsDisplayed()
                if (textScale == 1f) {
                    compose.onNode(hasText("Уведомления") and SemanticsMatcher.keyIsDefined(SemanticsProperties.Heading), useUnmergedTree = true).performScrollTo()
                    val prefix = "account-notifications-$width-${if (night) "dark" else "light"}"
                    val image = compose.onNodeWithTag("profile").captureToImage().asAndroidBitmap()
                    File(InstrumentationRegistry.getInstrumentation().targetContext.cacheDir, "$prefix.png").outputStream().use { image.compress(Bitmap.CompressFormat.PNG, 100, it) }
                }
            }
        }
    }

    @Composable private fun Frame(modifier: Modifier = Modifier, content: @Composable () -> Unit) {
        MeetSpaceTheme { Column(modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(20.dp)) { content() } }
    }
}
