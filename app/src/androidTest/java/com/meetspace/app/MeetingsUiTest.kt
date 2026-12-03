package com.meetspace.app

import androidx.compose.foundation.layout.Column
import androidx.activity.ComponentActivity
import androidx.activity.enableEdgeToEdge
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.SideEffect
import androidx.compose.ui.graphics.luminance
import androidx.core.view.WindowCompat
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.unit.DpSize
import android.graphics.Bitmap
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.Density
import com.meetspace.app.ui.*
import com.meetspace.core.designsystem.MeetSpaceTheme
import com.meetspace.core.model.*
import com.google.zxing.BinaryBitmap
import com.google.zxing.RGBLuminanceSource
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.QRCodeReader
import java.time.Instant
import java.time.LocalDate
import java.time.YearMonth
import java.time.ZoneId
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

/** Fake screen projections are confined to androidTest; mutations are checked through callbacks. */
@OptIn(ExperimentalTestApi::class)
class MeetingsUiTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test fun returningHomeWithExistingDetailDoesNotRedirectButNewCreationOpensCalls() {
        var state by mutableStateOf(detailState(meeting))
        var navigated: WorkspaceTab? = null
        compose.setContent {
            MeetSpaceTheme(ThemeMode.DARK) {
                Column(Modifier.width(420.dp).fillMaxHeight()) {
                    MeetingsWorkspace(WorkspaceTab.HOME, state, account, MeetingsActions(), { navigated = it })
                }
            }
        }
        compose.onNodeWithTag("home-dashboard").assertIsDisplayed()
        compose.runOnIdle { assertNull(navigated); state = detailState(meeting.copy(id = "new-meeting")) }
        compose.runOnIdle { assertEquals(WorkspaceTab.CALLS, navigated) }
    }

    @Test fun joiningPreviouslyOpenedMeetingFromHomeNavigatesAfterSuccess() {
        var state by mutableStateOf(detailState(meeting))
        var navigated: WorkspaceTab? = null
        compose.setContent {
            MeetSpaceTheme(ThemeMode.DARK) {
                Column(Modifier.width(420.dp).fillMaxHeight()) {
                    MeetingsWorkspace(WorkspaceTab.HOME, state, account,
                        MeetingsActions(join = { state = state.copy(mutationRevision = 1) }), { navigated = it })
                }
            }
        }
        compose.onNodeWithTag("home-join-call").performScrollTo().performClick()
        compose.onNodeWithTag("meeting-join-input").performTextInput("existing-invite")
        compose.onNodeWithTag("meeting-join-submit").performClick()
        compose.runOnIdle { assertEquals(WorkspaceTab.CALLS, navigated) }
        compose.onNodeWithTag("meeting-join-input").assertDoesNotExist()
    }

    @Test fun createFormValidatesEmptyTitleThenSubmitsTrimmedInputAndBlocksWhileBusy() {
        var state by mutableStateOf(ready)
        var sent: MeetingInput? = null
        compose.setContent { Screen(WorkspaceTab.HOME, state, MeetingsActions(create = { sent = it })) }
        compose.onNodeWithTag("home-new-call").performScrollTo().performClick()
        compose.onNodeWithTag("meeting-form-submit").performClick()
        compose.onNodeWithTag("meeting-form-error").assertExists()
        compose.runOnIdle { assertNull(sent) }
        compose.onNodeWithTag("meeting-form-title").performTextInput("  Team planning  ")
        compose.onNodeWithTag("meeting-form-submit").performClick()
        compose.runOnIdle {
            assertEquals("Team planning", sent!!.title)
            assertNull(sent!!.scheduledAt)
            state = state.copy(actionBusy = true)
        }
        compose.onNodeWithTag("meeting-form-submit").assertIsNotEnabled()
        compose.onNodeWithTag("meeting-form-title").assertIsNotEnabled()
    }

    @Test fun scheduleFormConvertsSelectedZoneToInstantAndChecksDuration() {
        var sent: MeetingInput? = null
        compose.setContent { Screen(WorkspaceTab.HOME, ready, MeetingsActions(create = { sent = it })) }
        compose.onNodeWithTag("home-schedule").performScrollTo().performClick()
        compose.onNodeWithTag("meeting-form-title").performTextInput("Future meeting")
        replace("meeting-form-date", "2030-10-11")
        replace("meeting-form-time", "15:30")
        compose.onNodeWithTag("meeting-form-zone-toggle").performScrollTo().performClick()
        replace("meeting-form-zone", "Europe/Moscow")
        replace("meeting-form-duration", "1441")
        compose.onNodeWithTag("meeting-form-submit").performClick()
        compose.onNodeWithTag("meeting-form-error").assertExists()
        compose.runOnIdle { assertNull(sent) }
        replace("meeting-form-duration", "45")
        compose.onNodeWithTag("meeting-form-submit").performClick()
        compose.runOnIdle {
            assertEquals(Instant.parse("2030-10-11T12:30:00Z"), sent!!.scheduledAt)
            assertEquals(45, sent!!.plannedDurationMin)
        }
    }

    @Test fun ambiguousDstFormRequiresExplicitOffsetBeforeSubmitting() {
        var sent: MeetingInput? = null
        compose.setContent { Screen(WorkspaceTab.HOME, ready, MeetingsActions(create = { sent = it })) }
        compose.onNodeWithTag("home-schedule").performScrollTo().performClick()
        compose.onNodeWithTag("meeting-form-title").performTextInput("DST planning")
        replace("meeting-form-date", "2030-11-03")
        replace("meeting-form-time", "01:30")
        compose.onNodeWithTag("meeting-form-zone-toggle").performScrollTo().performClick()
        replace("meeting-form-zone", "America/New_York")
        compose.onNodeWithTag("meeting-form-offset").assertExists()
        compose.onNodeWithTag("meeting-form-submit").performClick()
        compose.runOnIdle { assertNull(sent) }
        replace("meeting-form-offset", "-05:00")
        compose.onNodeWithTag("meeting-form-submit").performClick()
        compose.runOnIdle { assertEquals(Instant.parse("2030-11-03T06:30:00Z"), sent!!.scheduledAt) }
    }

    @Test fun invitationFormSubmitsEnteredCodeAndIsDisabledWhileServerPending() {
        var state by mutableStateOf(ready)
        var code: String? = null
        compose.setContent { Screen(WorkspaceTab.HOME, state, MeetingsActions(join = { code = it })) }
        compose.onNodeWithTag("home-join-call").performScrollTo().performClick()
        compose.onNodeWithTag("meeting-join-submit").assertIsNotEnabled()
        compose.onNodeWithTag("meeting-join-input").performTextInput("  fixture-invite  ")
        compose.onNodeWithTag("meeting-join-submit").performClick()
        compose.runOnIdle { assertEquals("fixture-invite", code); state = state.copy(actionBusy = true) }
        compose.onNodeWithTag("meeting-join-input").assertIsNotEnabled()
        compose.onNodeWithTag("meeting-join-submit").assertIsNotEnabled()
    }

    @Test fun listFiltersAndPaginationInvokeTheirActualCallbacks() {
        var filter: Pair<MeetingsView, MeetingsScope>? = null
        var more = 0
        val state = ready.copy(list = MeetingsLoad(MeetingPage(listOf(meeting), "opaque-next")))
        compose.setContent { Screen(WorkspaceTab.CALLS, state, MeetingsActions(listFilter = { view, scope -> filter = view to scope }, moreList = { more++ })) }
        compose.onNodeWithTag("meeting-view-past").performScrollTo().performClick()
        compose.runOnIdle { assertEquals(MeetingsView.PAST to MeetingsScope.ALL, filter) }
        compose.onNodeWithTag("meeting-scope-picker").performScrollTo().performClick()
        compose.onNodeWithTag("meeting-scope-owned").performClick()
        compose.runOnIdle { assertEquals(MeetingsView.UPCOMING to MeetingsScope.OWNED, filter) }
        revealMeetingItem("meeting-row-${meeting.id}").assertIsDisplayed()
        revealMeetingItem("meeting-more").performClick()
        compose.runOnIdle { assertEquals(1, more) }
    }

    @Test fun failedListPreservesRowsAndDoesNotMisrepresentFailureAsEmptyData() {
        val state = ready.copy(list = MeetingsLoad(MeetingPage(listOf(meeting), null), error = "Сервер недоступен."))
        compose.setContent { Screen(WorkspaceTab.CALLS, state) }
        revealMeetingItem("meeting-load-error").assertIsDisplayed()
        revealMeetingItem("meeting-row-${meeting.id}").assertIsDisplayed()
        compose.onNodeWithText("В этом разделе пока нет встреч").assertDoesNotExist()
    }

    @Test fun periodDialogRejectsReversedDatesAndAppliesInclusiveCalendarSelection() {
        var period: Pair<LocalDate?, LocalDate?>? = null
        compose.setContent { Screen(WorkspaceTab.CALLS, ready, MeetingsActions(listPeriod = { start, end -> period = start to end })) }
        compose.onNodeWithTag("calls-filters").performScrollTo().performClick()
        replace("meeting-filter-from", "11.03.2030")
        replace("meeting-filter-to", "10.03.2030")
        compose.onNodeWithTag("meeting-filter-apply").assertIsNotEnabled()
        compose.runOnIdle { assertNull(period) }
        replace("meeting-filter-from", "31.02.2030")
        compose.onNodeWithTag("meeting-filter-apply").assertIsNotEnabled()
        replace("meeting-filter-from", "10.03.2030")
        compose.onNodeWithTag("meeting-filter-from").assertTextEquals("10.03.2030")
        compose.onNodeWithTag("meeting-filter-from-calendar").performClick()
        compose.onNodeWithTag("meeting-filter-from-calendar-confirm").performClick()
        compose.onNodeWithTag("meeting-filter-from").assertTextEquals("10.03.2030")
        compose.onNodeWithTag("meeting-filter-apply").performClick()
        compose.runOnIdle { assertEquals(LocalDate.of(2030, 3, 10) to LocalDate.of(2030, 3, 10), period) }
        compose.onNodeWithTag("meeting-filter-apply").assertDoesNotExist()
    }

    @Test fun compactScopePickerDoesNotCollapseInsideScrollingFiltersAt390Dp() {
        var width by mutableStateOf(390.dp)
        var fontScale by mutableStateOf(1f)
        var chosen: MeetingsScope? = null
        var appliedPeriods = 0
        var observedSameRow = false
        var observedWrappedRow = false
        compose.setContent {
            DeviceConfigurationOverride(DeviceConfigurationOverride.ForcedSize(DpSize(width, 1000.dp))) {
                val density = LocalDensity.current
                CompositionLocalProvider(LocalDensity provides Density(density.density, fontScale)) {
                    MeetSpaceTheme { MeetingsWorkspace(WorkspaceTab.CALLS, ready, account,
                        MeetingsActions(listFilter = { _, scope -> chosen = scope }, listPeriod = { _, _ -> appliedPeriods++ }), {}) }
                }
            }
        }
        for (viewport in listOf(390.dp, 720.dp)) for (scale in listOf(1f, 1.5f)) {
            compose.runOnIdle { width = viewport; fontScale = scale }
            compose.onNodeWithTag("meeting-schedule").performScrollTo()
            assertReadableTextAtActualBounds(compose.onNodeWithText("Запланировать", useUnmergedTree = true), "Запланировать", singleLine = true)
            compose.onNodeWithTag("meeting-scope-picker").performScrollTo().assertIsDisplayed()
            assertReadableTextAtActualBounds(compose.onNodeWithText("Все мои встречи", useUnmergedTree = true), "Все мои встречи", singleLine = true)
            assertReadableTextAtActualBounds(compose.onNodeWithText("Период", useUnmergedTree = true), "Период", singleLine = true)
            val bounds = compose.onNodeWithTag("meeting-scope-picker").getUnclippedBoundsInRoot()
            assertTrue("The compact filter must not push the list away at width=$viewport, fontScale=$scale: $bounds", bounds.bottom - bounds.top <= 56.dp)
            val periodBounds = compose.onNodeWithTag("meeting-period").getUnclippedBoundsInRoot()
            // A phone with enlarged text wraps the two full labels; the other fixtures
            // have enough room to keep both controls on one row.
            val expectsWrappedRow = viewport == 390.dp && scale == 1.5f
            if (!expectsWrappedRow) {
                observedSameRow = true
                assertEquals("Filters that fit must share a top edge at width=$viewport, fontScale=$scale", bounds.top.value, periodBounds.top.value, 0.5f)
                assertTrue("Adjacent filters must not overlap", periodBounds.left >= bounds.right + 8.dp - 0.5.dp)
            } else {
                observedWrappedRow = true
                assertTrue("A filter that does not fit must wrap below without overlap at width=$viewport, fontScale=$scale",
                    periodBounds.top >= bounds.bottom + 8.dp - 0.5.dp)
                assertEquals("Wrapped filters must align to the same leading edge", bounds.left.value, periodBounds.left.value, 0.5f)
            }
            assertEquals("Filters must have equal heights at width=$viewport, fontScale=$scale", (bounds.bottom - bounds.top).value, (periodBounds.bottom - periodBounds.top).value, 0.5f)
            assertTrue("Both filters need a 48 dp touch target", (bounds.bottom - bounds.top) >= 48.dp && (periodBounds.bottom - periodBounds.top) >= 48.dp)
            compose.onNodeWithTag("meeting-period").performScrollTo().performClick()
            compose.onNodeWithTag("meeting-filter-from").assertExists()
            compose.onNodeWithTag("meeting-filter-apply").assertExists()
            androidx.test.uiautomator.UiDevice.getInstance(InstrumentationRegistry.getInstrumentation()).pressBack()
            compose.onNodeWithTag("meeting-filter-apply").assertDoesNotExist()
        }
        assertTrue("The fixtures must cover filters on the same row", observedSameRow)
        assertTrue("The fixtures must cover filters wrapping onto another row", observedWrappedRow)
        compose.runOnIdle { assertNull(chosen); assertEquals("Dismissing the period dialog must not apply a filter", 0, appliedPeriods) }
        compose.onNodeWithTag("meeting-scope-picker").performScrollTo().performClick()
        compose.onNodeWithTag("meeting-scope-owned").performClick()
        compose.runOnIdle { assertEquals(MeetingsScope.OWNED, chosen) }
    }

    @Test fun planningSwitchClearsScheduledPayloadWithoutPersistingTheForm() {
        var sent: MeetingInput? = null
        compose.setContent { Screen(WorkspaceTab.CALLS, ready, MeetingsActions(create = { sent = it })) }
        compose.onNodeWithTag("meeting-schedule").performScrollTo().performClick()
        compose.onNodeWithTag("meeting-form-title").performTextInput("Now")
        compose.onNodeWithTag("meeting-form-planned").performScrollTo().performClick()
        compose.onNodeWithTag("meeting-form-date").assertDoesNotExist()
        compose.onNodeWithTag("meeting-form-submit").performClick()
        compose.runOnIdle { assertEquals("Now", sent!!.title); assertNull(sent!!.scheduledAt); assertNull(sent!!.plannedDurationMin) }
    }

    @Test fun pendingListDoesNotShowSuccessfulEmptyState() {
        compose.setContent { Screen(WorkspaceTab.CALLS, ready.copy(list = MeetingsLoad(MeetingPage(emptyList(), null), loading = true))) }
        compose.onNodeWithText("В этом разделе пока нет встреч").assertDoesNotExist()
    }

    @Test fun calendarDayNavigationShowsLocalDayAndIncompletePageAction() {
        var chosenDay: LocalDate? = null
        var more = 0
        val date = LocalDate.of(2026, 10, 11)
        val calendarMeeting = meeting.copy(createdAt = Instant.parse("2026-10-10T22:00:00Z"))
        val feeds = MeetingsView.entries.associateWith { MeetingsLoad(MeetingPage(if (it == MeetingsView.UPCOMING) listOf(calendarMeeting) else emptyList(), if (it == MeetingsView.PAST) "another-page" else null)) }
        val state = ready.copy(calendarFeeds = feeds, calendarMonth = YearMonth.of(2026, 10), calendarDay = date, zone = ZoneId.of("Europe/Moscow"))
        compose.setContent { Screen(WorkspaceTab.CALENDAR, state, MeetingsActions(day = { chosenDay = it }, moreCalendar = { more++ })) }
        compose.onNodeWithTag("calendar-day-$date").performScrollTo().assertIsSelected().performClick()
        compose.runOnIdle { assertEquals(date, chosenDay) }
        compose.onNodeWithTag("meeting-row-${meeting.id}").performScrollTo().assertIsDisplayed()
        compose.onNodeWithTag("calendar-more").performScrollTo().performClick()
        compose.runOnIdle { assertEquals(1, more) }
        compose.onNodeWithTag("calendar-next").performScrollTo().performClick()
        compose.runOnIdle { assertEquals(date.plusWeeks(1), chosenDay) }
    }

    @Test fun calendarReindexesLoadedMeetingsWhenTimeZoneCrossesMidnight() {
        val date = LocalDate.of(2026, 10, 12)
        val late = meeting.copy(id = "near-midnight", title = "Ночная встреча", status = "scheduled",
            scheduledAt = Instant.parse("2026-10-12T23:30:00Z"))
        val duplicate = late.copy(title = "Дублирующая проекция")
        val feeds = MeetingsView.entries.associateWith { view ->
            MeetingsLoad(MeetingPage(when (view) {
                MeetingsView.UPCOMING -> listOf(late)
                MeetingsView.ACTIVE -> listOf(duplicate)
                MeetingsView.PAST -> emptyList()
            }, null))
        }
        var state by mutableStateOf(ready.copy(calendarFeeds = feeds, calendarDay = date, zone = ZoneId.of("UTC")))
        val opened = mutableListOf<String>()
        val actions = MeetingsActions(
            open = { opened += it },
            day = { state = state.copy(calendarDay = it) },
        )
        compose.setContent { Screen(WorkspaceTab.CALENDAR, state, actions, width = 390) }

        val row = compose.onNodeWithTag("meeting-row-${late.id}")
        row.performScrollTo().assertIsDisplayed()
        compose.onNodeWithText(duplicate.title).assertDoesNotExist()
        compose.runOnIdle { state = state.copy(zone = ZoneId.of("Europe/Moscow")) }
        row.assertDoesNotExist()
        val nextDay = date.plusDays(1)
        // The prior scroll to the meeting can leave the week strip above the viewport.
        compose.onNodeWithTag("calendar-day-$nextDay").performSemanticsAction(SemanticsActions.OnClick) { assertTrue(it()) }
        compose.runOnIdle { assertEquals(nextDay, state.calendarDay) }
        row.performScrollTo().assertIsDisplayed().performClick()
        compose.runOnIdle { assertEquals(listOf(late.id), opened) }
    }

    @Test fun calendarMenuKeepsFiltersAndRefreshAccessibleWithLargeText() {
        var scope: MeetingsScope? = null
        var refreshed = 0
        var state by mutableStateOf(screenshotState)
        compose.setContent {
            DeviceConfigurationOverride(DeviceConfigurationOverride.ForcedSize(DpSize(430.dp, 932.dp))) {
                val density = LocalDensity.current
                CompositionLocalProvider(LocalDensity provides Density(density.density, 1.5f)) {
                    MeetSpaceTheme { MeetingsWorkspace(WorkspaceTab.CALENDAR, state, account,
                        MeetingsActions(calendarFilter = { scope = it }, refreshCalendar = { refreshed++ }), {}) }
                }
            }
        }
        compose.onNodeWithTag("calendar-menu").performClick()
        compose.onNodeWithTag("calendar-filters").performClick()
        compose.onNodeWithTag("meeting-scope-owned").performScrollTo().performClick()
        compose.runOnIdle { assertEquals(MeetingsScope.OWNED, scope) }
        compose.onNodeWithTag("calendar-menu").performScrollTo().performClick()
        compose.onNodeWithTag("calendar-refresh").performClick()
        compose.runOnIdle {
            assertEquals(1, refreshed)
            state = state.copy(calendarFeeds = state.calendarFeeds.mapValues { it.value.copy(loading = true) })
        }
        compose.onNodeWithTag("calendar-menu").performClick()
        compose.onNodeWithTag("calendar-refresh").assertIsNotEnabled()
    }

    @Test fun ownerScheduledDetailsAllowScheduleAndRequireCancelConfirmation() {
        var changed: Pair<String, MeetingTransition>? = null
        compose.setContent { Screen(WorkspaceTab.CALLS, detailState(meeting.copy(status = "scheduled", scheduledAt = at.plusSeconds(3600))), MeetingsActions(transition = { id, transition -> changed = id to transition })) }
        compose.onNodeWithTag("meeting-detail-start").performScrollTo().assertIsDisplayed()
        compose.onNodeWithTag("meeting-detail-start-icon", useUnmergedTree = true).assertIsDisplayed()
        compose.onNodeWithTag("meeting-detail-edit").performScrollTo().assertIsDisplayed()
        compose.onNodeWithTag("meeting-detail-edit-icon", useUnmergedTree = true).assertIsDisplayed()
        compose.onNodeWithTag("meeting-detail-join").assertDoesNotExist()
        compose.onNodeWithTag("meeting-detail-cancel").performScrollTo().performClick()
        compose.runOnIdle { assertNull(changed) }
        compose.onNodeWithTag("meeting-confirm-transition").performClick()
        compose.runOnIdle { assertEquals(meeting.id to MeetingTransition.CANCEL, changed) }
    }

    @Test fun meetingDetailIconsKeepAccessibleLabelsAndWorkingActionsAtLargeText() {
        var state by mutableStateOf(detailState(meeting.copy(status = "active", inviteCode = "fixture-invite"))
            .copy(self = MeetingsLoad(member.copy(status = "joined"))))
        var left: String? = null
        var called: String? = null
        var recordings: String? = null
        var transition: MeetingTransition? = null
        compose.setContent {
            DeviceConfigurationOverride(DeviceConfigurationOverride.ForcedSize(DpSize(390.dp, 844.dp))) {
                val density = LocalDensity.current
                CompositionLocalProvider(LocalDensity provides Density(density.density, 1.5f)) {
                    Screen(WorkspaceTab.CALLS, state, MeetingsActions(
                        leave = { left = it }, call = { called = it.id }, recordings = { recordings = it },
                        transition = { _, value -> transition = value },
                    ), width = 390)
                }
            }
        }
        compose.onNodeWithTag("meeting-detail-recordings").performScrollTo()
        screenshot("meeting-actions.png", File(InstrumentationRegistry.getInstrumentation().targetContext.filesDir, "ssh-access-icons"))
        listOf(
            "meeting-detail-leave" to "Выйти из встречи",
            "meeting-call" to "Подключиться к звонку",
            "meeting-invite-link-action" to "Пригласить по ссылке",
            "meeting-add-to-folder" to "Добавить в папку",
            "meeting-detail-finish" to "Завершить для всех",
            "meeting-detail-recordings" to "Записи и материалы",
        ).forEach { (tag, label) ->
            compose.onNodeWithTag(tag).performScrollTo().assertIsDisplayed().assertTextEquals(label)
            compose.onNodeWithTag("$tag-icon", useUnmergedTree = true)
                .assertIsDisplayed().assertWidthIsEqualTo(20.dp).assertHeightIsEqualTo(20.dp)
                .assert(SemanticsMatcher.keyNotDefined(SemanticsProperties.ContentDescription))
            assertReadableTextAtActualBounds(compose.onNode(hasText(label) and hasAnyAncestor(hasTestTag(tag)), useUnmergedTree = true), label)
        }
        compose.onNodeWithTag("meeting-detail-leave").performScrollTo().performClick()
        compose.onNodeWithTag("meeting-call").performScrollTo().performClick()
        compose.onNodeWithTag("meeting-detail-recordings").performScrollTo().performClick()
        compose.runOnIdle {
            assertEquals(meeting.id, left)
            assertEquals(meeting.id, called)
            assertEquals(meeting.id, recordings)
            state = state.copy(actionBusy = true)
        }
        listOf("meeting-detail-leave", "meeting-call", "meeting-detail-finish").forEach { tag ->
            compose.onNodeWithTag(tag).performScrollTo().assertIsNotEnabled()
        }
        compose.runOnIdle { state = state.copy(actionBusy = false) }
        compose.onNodeWithTag("meeting-detail-finish").performScrollTo().performClick()
        compose.runOnIdle { assertNull(transition) }
        compose.onNodeWithTag("meeting-confirm-transition-icon", useUnmergedTree = true).assertIsDisplayed()
        compose.onNodeWithTag("meeting-confirm-transition").performClick()
        compose.runOnIdle { assertEquals(MeetingTransition.FINISH, transition) }
    }

    @Test fun meetingActionsOpenInvitationWithScannableLinkAndNameOrEmailFlow() {
        val code = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdef"
        val link = "https://fixture.example.test/i/$code"
        val item = meeting.copy(title = "Обсуждение новой версии", status = "active", inviteUrl = "/api/v1/conference-invites/$code")
        var state by mutableStateOf(ready.copy(listView = MeetingsView.ACTIVE, list = MeetingsLoad(MeetingPage(listOf(item), null))))
        val searches = mutableListOf<String>()
        var invited: List<String>? = null
        val actions = MeetingsActions(
            open = { id -> assertEquals(item.id, id); state = state.copy(detailId = id, detail = MeetingsLoad(item)) },
            invitations = MeetingRoomActions(searchUsers = { searches += it }, invite = { _, emails -> invited = emails }),
        )
        compose.setContent { MeetSpaceTheme(ThemeMode.LIGHT) { MeetingsWorkspace(WorkspaceTab.CALLS, state, account, actions, {}) } }
        revealMeetingItem("meeting-options-${item.id}").performClick()
        compose.onNodeWithTag("meeting-detail-back").assertIsDisplayed()
        compose.onNodeWithTag("meeting-detail-refresh").assertDoesNotExist()
        compose.onNodeWithText("Скопировать приглашение").assertDoesNotExist()
        compose.onNodeWithText("Пригласить участников").assertDoesNotExist()
        if (InstrumentationRegistry.getArguments().getString("designScreenshots") == "true") captureDesignDialog("meeting-actions", "light")
        compose.onNodeWithTag("meeting-invite-link-action").performScrollTo().performClick()
        compose.onNodeWithTag("meeting-invite-link").assertTextEquals(link)
        compose.waitUntilAtLeastOneExists(hasTestTag("meeting-invite-qr"), 5_000)
        val qr = compose.onNodeWithTag("meeting-invite-qr")
        qr.performScrollTo()
        val bitmap = qr.captureToImage().asAndroidBitmap()
        val pixels = IntArray(bitmap.width * bitmap.height)
        bitmap.getPixels(pixels, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
        val codeImage = BinaryBitmap(HybridBinarizer(RGBLuminanceSource(bitmap.width, bitmap.height, pixels)))
        assertEquals(link, QRCodeReader().decode(codeImage).text)
        if (InstrumentationRegistry.getArguments().getString("designScreenshots") == "true") captureDesignDialog("meeting-invite", "light")
        compose.onNodeWithTag("meeting-invite-copy").performScrollTo().performClick()
        compose.onNodeWithText("Ссылка скопирована").assertIsDisplayed()
        compose.onNodeWithTag("meeting-invite-by-name").performScrollTo().performClick()
        compose.runOnIdle { assertEquals(listOf(""), searches) }
        compose.onNodeWithTag("invitation-emails").performScrollTo().performTextInput("guest@example.test")
        compose.onNodeWithTag("invitation-send").performClick()
        compose.runOnIdle { assertEquals(listOf("guest@example.test"), invited) }
    }

    @Test fun meetingActionsAddToSelectedFolderAndReturnAfterSave() {
        val item = meeting.copy(status = "active")
        var state by mutableStateOf(detailState(item))
        var selected: Set<String>? = null
        val actions = MeetingsActions(folders = MeetingFolderActions(
            load = { id ->
                assertEquals(item.id, id)
                state = state.copy(folderAssignment = MeetingFolderAssignmentState(
                    meetingId = id, folders = listOf(ChatFolder("team", "Команда"), ChatFolder("archive", "Архив", contains = true)),
                ))
            },
            add = { ids ->
                selected = ids
                state = state.copy(folderAssignment = state.folderAssignment.copy(saved = true))
            },
            close = { state = state.copy(folderAssignment = MeetingFolderAssignmentState()) },
        ))
        compose.setContent { Screen(WorkspaceTab.CALLS, state, actions) }
        compose.onNodeWithTag("meeting-add-to-folder").performScrollTo().performClick()
        compose.onNodeWithTag("meeting-folder-option-archive").assertIsOn().assertIsNotEnabled()
        compose.onNodeWithTag("meeting-folder-save").assertIsNotEnabled()
        compose.onNodeWithTag("meeting-folder-option-team").performClick().assertIsOn()
        compose.onNodeWithTag("meeting-folder-save").performScrollTo().performClick()
        compose.runOnIdle { assertEquals(setOf("team"), selected) }
        compose.onNodeWithTag("meeting-folder-dialog").assertDoesNotExist()
        compose.onNodeWithTag("meeting-detail-dialog").assertIsDisplayed()
    }

    @Test fun cohostAndUnknownStatusesDoNotGrantOwnerActions() {
        var state by mutableStateOf(detailState(meeting.copy(ownerId = "someone-else", status = "active")).copy(self = MeetingsLoad(member.copy(role = "co_host", status = "joined"))))
        compose.setContent { Screen(WorkspaceTab.CALLS, state) }
        compose.onNodeWithTag("meeting-detail-finish").assertDoesNotExist()
        compose.onNodeWithTag("meeting-detail-edit").assertDoesNotExist()
        compose.onNodeWithTag("meeting-detail-leave").assertExists()
        compose.runOnIdle { state = detailState(meeting.copy(status = "future-state")) }
        compose.onNodeWithTag("meeting-detail-start").assertDoesNotExist()
        compose.onNodeWithTag("meeting-detail-join").assertDoesNotExist()
        compose.onNodeWithTag("meeting-detail-cancel").assertDoesNotExist()
    }

    @Test fun waitingMemberSeesAdmissionAndCannotJoinAsAdmitted() {
        val state = detailState(meeting.copy(ownerId = "other", status = "active")).copy(self = MeetingsLoad(member.copy(role = "participant", status = "waiting", admissionState = "waiting")))
        compose.setContent { Screen(WorkspaceTab.CALLS, state) }
        compose.onNodeWithTag("meeting-membership").performScrollTo().assertIsDisplayed()
        compose.onNodeWithTag("meeting-detail-join").assertDoesNotExist()
        compose.onNodeWithTag("meeting-detail-leave").assertExists()
    }

    @Test fun accountNameValidationTrimAndBusyState() {
        var state by mutableStateOf(ready)
        var sent: String? = null
        compose.setContent { Screen(WorkspaceTab.PROFILE, state, MeetingsActions(updateProfile = { sent = it })) }
        compose.onNodeWithTag("account-save").assertIsNotEnabled()
        replace("account-name", " ")
        compose.onNodeWithTag("account-save").assertIsNotEnabled()
        replace("account-name", "A".repeat(101))
        compose.onNodeWithTag("account-save").assertIsNotEnabled()
        replace("account-name", "  Updated name  ")
        compose.onNodeWithTag("account-save").performScrollTo().performClick()
        compose.runOnIdle { assertEquals("Updated name", sent); state = state.copy(profileBusy = true) }
        compose.onNodeWithTag("account-name").assertIsNotEnabled()
        compose.onNodeWithTag("account-save").assertIsNotEnabled()
    }

    @Test fun uncertainCreationDisablesCreateButKeepsExplicitReconciliationAction() {
        var acknowledged = 0
        compose.setContent { Screen(WorkspaceTab.HOME, ready.copy(creationUncertain = true), MeetingsActions(acknowledgeUncertainCreate = { acknowledged++ })) }
        compose.onNodeWithTag("home-new-call").performScrollTo().assertIsNotEnabled()
        compose.onNodeWithTag("home-schedule").performScrollTo().assertIsNotEnabled()
        compose.onNodeWithTag("meeting-acknowledge-uncertain").performScrollTo().performClick()
        compose.runOnIdle { assertEquals(1, acknowledged) }
    }

    @Test fun compactDetailsUseModalAndTransientFormDoesNotSurviveRestoration() {
        var state by mutableStateOf(detailState(meeting))
        val restoration = StateRestorationTester(compose)
        restoration.setContent { Screen(WorkspaceTab.CALLS, state, width = 360) }
        compose.onNodeWithTag("meeting-detail-dialog").assertExists()
        screenshot("stage05-compact-details.png")
        compose.runOnIdle { state = ready }
        compose.onNodeWithTag("meeting-create").performScrollTo().performClick()
        compose.onNodeWithTag("meeting-form-title").performTextInput("Temporary private draft")
        restoration.emulateSavedInstanceStateRestore()
        compose.onNodeWithTag("meeting-form-title").assertDoesNotExist()
    }

    @Test fun tabletShowsModalAndRetainsOwnerActions() {
        val context = androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().targetContext
        org.junit.Assume.assumeTrue("Two-pane check requires a wide device window", context.resources.configuration.screenWidthDp >= 780)
        var transition: MeetingTransition? = null
        compose.setContent {
            Screen(WorkspaceTab.CALLS, detailState(meeting), MeetingsActions(transition = { _, value -> transition = value }), width = 1000)
        }
        compose.onNodeWithTag("meeting-detail-dialog").assertExists()
        screenshot("stage05-tablet-details.png")
        compose.onNodeWithTag("meeting-detail-start").performScrollTo().performClick()
        compose.runOnIdle { assertEquals(MeetingTransition.START, transition) }
    }

    @Test fun recordingsShortcutOpensMeetingSelectorAndHistoryOpensScopedRecordings() {
        var state by mutableStateOf(ready)
        var selected: String? = "not-called"
        compose.setContent { Screen(WorkspaceTab.CALLS, state, MeetingsActions(recordings = { selected = it })) }
        compose.onNodeWithTag("meeting-recordings").performClick()
        compose.runOnIdle {
            assertNull(selected)
            state = detailState(meeting.copy(status = "finished"))
        }
        compose.onNodeWithTag("meeting-detail-recordings").performScrollTo().performClick()
        compose.runOnIdle { assertEquals(meeting.id, selected) }
    }

    @Test fun callSearchOnlyFiltersLoadedRowsAndKeepsPaginationAvailable() {
        var more = 0
        val state = ready.copy(list = MeetingsLoad(MeetingPage(listOf(meeting, meeting.copy(id = "other", title = "Разработка")), "next")), listView = MeetingsView.PAST)
        compose.setContent {
            MeetSpaceTheme(ThemeMode.DARK) {
                Column(Modifier.width(420.dp).fillMaxHeight()) {
                    MeetingsWorkspace(WorkspaceTab.CALLS, state, account, MeetingsActions(moreList = { more++ }), {}, callsSearchVisible = true)
                }
            }
        }
        compose.onNodeWithTag("calls-search").performScrollTo().performTextInput("Разработка")
        revealMeetingItem("meeting-row-other").assertIsDisplayed()
        compose.onNodeWithTag("meeting-row-${meeting.id}").assertDoesNotExist()
        revealMeetingItem("meeting-more").performClick()
        compose.runOnIdle { assertEquals(1, more) }
        revealMeetingItem("calls-search").performTextClearance()
        revealMeetingItem("meeting-row-${meeting.id}").assertIsDisplayed()
    }

    @Test fun primaryCreationAndSchedulingShareUncertainResultGuard() {
        var state by mutableStateOf(ready.copy(creationUncertain = true))
        var filter: Pair<MeetingsView, MeetingsScope>? = null
        compose.setContent { Screen(WorkspaceTab.CALLS, state, MeetingsActions(listFilter = { view, scope -> filter = view to scope })) }
        compose.onNodeWithTag("meeting-create").performScrollTo().assertIsNotEnabled()
        compose.onNodeWithTag("meeting-schedule").performScrollTo().assertIsNotEnabled()
        compose.onNodeWithTag("meeting-join").performScrollTo().assertIsEnabled()
        compose.runOnIdle { state = state.copy(listView = MeetingsView.PAST) }
        compose.onNodeWithText("Проверить список встреч").performScrollTo().performClick()
        compose.runOnIdle { assertEquals(MeetingsView.UPCOMING to MeetingsScope.ALL, filter) }
    }

    @Test fun callsDateRowsDoNotInventDurationOrParticipants() {
        val state = ready.copy(listView = MeetingsView.PAST, list = MeetingsLoad(MeetingPage(listOf(meeting.copy(status = "finished")), null)))
        compose.setContent { Screen(WorkspaceTab.CALLS, state) }
        revealMeetingItem("meeting-row-${meeting.id}").assertIsDisplayed()
        compose.onNodeWithText("Завершена").assertExists()
        compose.onAllNodes(hasText("мин", substring = true)).assertCountEquals(0)
        compose.onAllNodes(hasText("Участников:", substring = true)).assertCountEquals(0)
    }

    @Test fun catalogueKeepsStatusScopeAndMeetingNavigationAvailable() {
        var opened: String? = null
        compose.setContent { Screen(WorkspaceTab.CALLS, ready.copy(list = MeetingsLoad(MeetingPage(listOf(meeting), null))), MeetingsActions(open = { opened = it })) }
        compose.onNodeWithTag("calls").assertIsDisplayed()
        compose.onNodeWithTag("meeting-view-upcoming").performScrollTo().assertIsSelected()
        revealMeetingItem("calls-loaded-count").assertIsDisplayed()
        compose.onNodeWithContentDescription("Обновить встречи").assertDoesNotExist()
        compose.onNodeWithText("Открыть", substring = false).assertDoesNotExist()
        revealMeetingItem("meeting-title-${meeting.id}").performClick()
        compose.runOnIdle { assertEquals(meeting.id, opened) }
        compose.onNodeWithTag("calls").assertIsDisplayed()
    }

    @Test fun activeMeetingTitleOpensPrejoinWhileOptionsKeepDetailsAvailable() {
        val active = meeting.copy(status = "active", startedAt = at)
        val state = ready.copy(listView = MeetingsView.ACTIVE, list = MeetingsLoad(MeetingPage(listOf(active), null)))
        val joined = mutableListOf<Meeting>()
        val opened = mutableListOf<String>()
        compose.setContent { Screen(WorkspaceTab.CALLS, state, MeetingsActions(open = { opened += it }, call = { joined += it })) }

        revealMeetingItem("meeting-title-${active.id}").performClick()
        compose.runOnIdle {
            assertEquals(listOf(active), joined)
            assertTrue(opened.isEmpty())
        }
        revealMeetingItem("meeting-options-${active.id}").performClick()
        compose.runOnIdle {
            assertEquals(listOf(active), joined)
            assertEquals(listOf(active.id), opened)
        }
    }

    @Test fun longMeetingTitleStaysReadableAndSeparateFromOptionsWithLargeText() {
        val title = "Обсуждение новой версии приложения и планирование работы команды"
        var fontScale by mutableStateOf(1.5f)
        var opened: String? = null
        val state = ready.copy(list = MeetingsLoad(MeetingPage(listOf(meeting.copy(title = title, status = "active", startedAt = at, participantCount = 8)), null)))
        compose.setContent {
            DeviceConfigurationOverride(DeviceConfigurationOverride.ForcedSize(DpSize(390.dp, 844.dp))) {
                val density = LocalDensity.current
                CompositionLocalProvider(LocalDensity provides Density(density.density, fontScale)) {
                    MeetSpaceTheme { CallsDashboard(state, account, MeetingsActions(open = { opened = it }), {}, {}, {}, {}) }
                }
            }
        }
        for (scale in listOf(1.5f, 2f)) {
            compose.runOnIdle { fontScale = scale; opened = null }
            val titleNode = revealMeetingItem("meeting-title-${meeting.id}", useUnmergedTree = true)
            assertReadableTextAtActualBounds(titleNode, title)
            val titleBounds = titleNode.getUnclippedBoundsInRoot()
            val options = compose.onNodeWithTag("meeting-options-${meeting.id}")
            val optionsBounds = options.getUnclippedBoundsInRoot()
            assertTrue("Options must retain a 48 dp touch target", (optionsBounds.right - optionsBounds.left) >= 48.dp && (optionsBounds.bottom - optionsBounds.top) >= 48.dp)
            assertTrue("The long title must not overlap options at fontScale=$scale",
                titleBounds.left >= optionsBounds.right || titleBounds.right <= optionsBounds.left ||
                    titleBounds.top >= optionsBounds.bottom || titleBounds.bottom <= optionsBounds.top)
            titleNode.performClick()
            compose.runOnIdle { assertEquals(meeting.id, opened); opened = null }
            options.performScrollTo().performClick()
            compose.runOnIdle { assertEquals(meeting.id, opened) }
        }
    }

    @Test fun longCatalogueComposesOnlyVisibleRowsWhileKeepingPaginationAndSearch() {
        val meetings = List(520) { index ->
            meeting.copy(id = "large-$index", title = "Встреча №$index", scheduledAt = at.plusSeconds(index * 60L))
        }
        var state by mutableStateOf(ready.copy(list = MeetingsLoad(MeetingPage(meetings, "next"))))
        val opened = mutableListOf<String>()
        var pages = 0
        val actions = MeetingsActions(
            open = { opened += it },
            moreList = {
                pages++
                state = state.copy(list = MeetingsLoad(MeetingPage(meetings + meeting.copy(id = "appended", title = "Итоги года"), null)))
            },
        )
        compose.setContent {
            DeviceConfigurationOverride(DeviceConfigurationOverride.ForcedSize(DpSize(390.dp, 844.dp))) {
                Screen(WorkspaceTab.CALLS, state, actions, width = 390)
            }
        }
        val rowMatcher = SemanticsMatcher("synthetic catalogue row") {
            it.config.getOrNull(SemanticsProperties.TestTag)?.startsWith("meeting-row-large-") == true
        }
        val initialRows = compose.onAllNodes(rowMatcher).fetchSemanticsNodes().size
        android.util.Log.i("MeetSpaceAudit04", "catalogue_total=${meetings.size} composed_rows=$initialRows")
        assertTrue("The whole list was composed ($initialRows of ${meetings.size})", initialRows in 1..16)
        revealMeetingItem("meeting-title-large-417").performClick()
        compose.runOnIdle { assertEquals(listOf("large-417"), opened) }
        revealMeetingItem("meeting-more").performClick()
        compose.runOnIdle { assertEquals(1, pages) }
        revealMeetingItem("meeting-row-appended").assertIsDisplayed()
        revealMeetingItem("calls-search").performTextInput("  итоги ГОДА ")
        revealMeetingItem("meeting-title-appended").assertIsDisplayed().performClick()
        compose.runOnIdle { assertEquals(listOf("large-417", "appended"), opened) }
        assertEquals(0, compose.onAllNodes(rowMatcher).fetchSemanticsNodes().size)
    }

    /** Opt-in images contain only deterministic fixtures and never access a server. */
    @Test fun captureMeetingListLayoutFixtures() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        org.junit.Assume.assumeTrue("Opt-in meeting list screenshots", InstrumentationRegistry.getArguments().getString("meetingLayoutScreenshots") == "true")
        compose.runOnUiThread {
            compose.activity.enableEdgeToEdge()
            compose.activity.window.isNavigationBarContrastEnforced = false
        }
        var size by mutableStateOf(DpSize(390.dp, 844.dp))
        var theme by mutableStateOf(ThemeMode.LIGHT)
        val fixture = ready.copy(listView = MeetingsView.ACTIVE, list = MeetingsLoad(MeetingPage(listOf(
            meeting.copy(id = "layout-active", title = "Обсуждение новой версии приложения и планирование работы команды", status = "active", startedAt = at, participantCount = 8),
            meeting.copy(id = "layout-closed", title = "Итоги встречи команды", status = "finished", startedAt = at, finishedAt = at.plusSeconds(2700), participantCount = 5),
            meeting.copy(id = "layout-undated", title = "Открытая комната для коллег", status = "created", participantCount = 4),
        ), null)))
        compose.setContent {
            DeviceConfigurationOverride(DeviceConfigurationOverride.ForcedSize(size)) {
                MeetSpaceTheme(theme) {
                    androidx.compose.material3.Surface(color = MaterialTheme.colorScheme.background) {
                        CallsDashboard(fixture, account, MeetingsActions(), {}, {}, {}, {})
                    }
                }
            }
        }
        val directory = File(instrumentation.targetContext.filesDir, "meetings-layout")
        assertTrue(directory.isDirectory || directory.mkdirs())
        for (viewport in listOf(DpSize(390.dp, 844.dp), DpSize(720.dp, 1000.dp), DpSize(1194.dp, 834.dp))) {
            for (mode in listOf(ThemeMode.LIGHT, ThemeMode.DARK)) {
                compose.runOnIdle { size = viewport; theme = mode }
                for ((part, tag) in listOf("top" to "meeting-create", "list" to "meeting-row-layout-active", "materials" to "meeting-row-layout-closed")) {
                    revealMeetingItem(tag)
                    compose.waitForIdle()
                    val bitmap = compose.onNodeWithTag("calls").captureToImage().asAndroidBitmap()
                    val file = File(directory, "${viewport.width.value.toInt()}x${viewport.height.value.toInt()}-${mode.name.lowercase()}-$part.png")
                    file.outputStream().use { assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
                }
            }
        }
    }

    @Test fun meetingsStageUses780DpButCalendarSidebarRequires840Dp() {
        var width by mutableStateOf(780.dp)
        var tab by mutableStateOf(WorkspaceTab.CALLS)
        compose.setContent {
            DeviceConfigurationOverride(DeviceConfigurationOverride.ForcedSize(DpSize(width, 900.dp))) {
                MeetSpaceTheme { MeetingsWorkspace(tab, screenshotState, account, MeetingsActions(), {}) }
            }
        }
        compose.onNodeWithTag("calls-wide").assertIsDisplayed()
        compose.runOnIdle { width = 779.dp }
        compose.onNodeWithTag("calls-compact").assertIsDisplayed()
        compose.runOnIdle { tab = WorkspaceTab.CALENDAR; width = 780.dp }
        compose.onNodeWithTag("calendar-compact").assertExists()
        compose.runOnIdle { width = 839.dp }
        compose.onNodeWithTag("calendar-wide").assertDoesNotExist()
        compose.runOnIdle { width = 840.dp }
        compose.onNodeWithTag("calendar-wide").assertExists()
    }

    /** Explicit fixture capture only; no repository or network is used. */
    @Test fun captureCallsCalendarAndMeetingsScreenshots() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val args = InstrumentationRegistry.getArguments()
        org.junit.Assume.assumeTrue("Opt-in design screenshots", args.getString("designScreenshots") == "true")
        val theme = args.getString("designTheme", "dark")
        require(theme in setOf("light", "dark"))
        compose.runOnUiThread { compose.activity.enableEdgeToEdge() }
        compose.setContent {
            MeetSpaceTheme(if (theme == "dark") ThemeMode.DARK else ThemeMode.LIGHT) {
                val lightBars = MaterialTheme.colorScheme.background.luminance() > .5f
                SideEffect {
                    WindowCompat.getInsetsController(compose.activity.window, compose.activity.window.decorView).apply {
                        isAppearanceLightStatusBars = lightBars
                        isAppearanceLightNavigationBars = lightBars
                    }
                }
                FoundationUi(FoundationUiState(FoundationScreen.WORKSPACE, account),
                    onConnect = {}, onSelectProfile = {}, onRemoveProfile = {}, onLogin = { _, _ -> }, onLogout = {}, onTheme = {}, onNavigate = {}, onClearMessage = {},
                    onCallsSearch = {},
                    workspaceContent = { tab, onTab -> MeetingsWorkspace(tab, screenshotState, account, MeetingsActions(), onTab,
                        notificationBell = { NotificationBell(0, false, {}) }) })
            }
        }
        // Fixture navigation invokes callbacks without creating pointer press/ripple effects.
        compose.onNodeWithTag("tab-calls").performSemanticsAction(SemanticsActions.OnClick) { assertTrue(it()) }
        captureDesign("calls", theme)
        captureDesign("meetings", theme)
        compose.onNodeWithTag("calls-calendar").performSemanticsAction(SemanticsActions.OnClick) { assertTrue(it()) }
        captureDesign("calendar", theme)
        compose.onNodeWithTag("calendar-schedule").performScrollTo().performSemanticsAction(SemanticsActions.OnClick) { assertTrue(it()) }
        captureDesignDialog("schedule", theme)
    }

    private fun captureDesignDialog(screen: String, theme: String) {
        compose.mainClock.advanceTimeBy(1_000)
        compose.waitForIdle()
        // Dialog windows have a platform fade independent of the Compose test clock.
        android.os.SystemClock.sleep(450)
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val directory = checkNotNull(context.getExternalFilesDir("screenshots"))
        check(directory.isDirectory || directory.mkdirs())
        val configuration = context.resources.configuration
        val file = File(directory, "$screen-$theme-${configuration.screenWidthDp}x${configuration.screenHeightDp}-font${configuration.fontScale}.png")
        assertTrue(androidx.test.uiautomator.UiDevice.getInstance(instrumentation).takeScreenshot(file))
    }

    private fun captureDesign(screen: String, theme: String) {
        compose.mainClock.advanceTimeBy(1_000)
        compose.waitForIdle()
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val directory = checkNotNull(context.getExternalFilesDir("screenshots"))
        check(directory.isDirectory || directory.mkdirs())
        val configuration = context.resources.configuration
        val file = File(directory, "$screen-$theme-${configuration.screenWidthDp}x${configuration.screenHeightDp}-font${configuration.fontScale}.png")
        val image = compose.onNodeWithTag("workspace").captureToImage().asAndroidBitmap()
        file.outputStream().use { assertTrue(image.compress(Bitmap.CompressFormat.PNG, 100, it)) }
    }

    private fun screenshot(name: String, directory: File? = null) {
        val instrumentation = androidx.test.platform.app.InstrumentationRegistry.getInstrumentation()
        val device = androidx.test.uiautomator.UiDevice.getInstance(instrumentation)
        compose.waitForIdle()
        android.os.SystemClock.sleep(450)
        val target = directory ?: instrumentation.targetContext.cacheDir
        assertTrue(target.isDirectory || target.mkdirs())
        assertTrue(device.takeScreenshot(File(target, name)))
    }

    private fun revealMeetingItem(tag: String, useUnmergedTree: Boolean = false): SemanticsNodeInteraction {
        val key = when {
            tag.startsWith("meeting-row-") -> "meeting:${tag.removePrefix("meeting-row-")}"
            tag.startsWith("meeting-title-") -> "meeting:${tag.removePrefix("meeting-title-")}"
            tag.startsWith("meeting-options-") -> "meeting:${tag.removePrefix("meeting-options-")}"
            tag == "meeting-more" -> "list-more"
            tag == "meeting-load-error" -> "list-status"
            tag == "calls-loaded-count" -> "list-caption"
            else -> "list-controls"
        }
        if (compose.onAllNodesWithTag(tag, useUnmergedTree).fetchSemanticsNodes().isEmpty()) {
            compose.onNodeWithTag("meeting-catalogue", useUnmergedTree).performScrollToKey(key)
        }
        return compose.onNodeWithTag(tag, useUnmergedTree).performScrollTo()
    }

    private fun replace(tag: String, value: String) {
        compose.onNodeWithTag(tag).performScrollTo().performTextClearance()
        compose.onNodeWithTag(tag).performTextInput(value)
    }

    @Composable private fun Screen(tab: WorkspaceTab, state: MeetingsUiState, actions: MeetingsActions = MeetingsActions(), width: Int = 360) {
        MeetSpaceTheme(ThemeMode.LIGHT) {
            Column(Modifier.width(width.dp).fillMaxHeight()) {
                MeetingsWorkspace(tab, state, account, actions, {})
            }
        }
    }

    companion object {
        private val at = Instant.parse("2026-10-11T12:00:00Z")
        private val meeting = Meeting("fixture-meeting", "current-user", "Planning", "", "", "created", at, at)
        private val member = MeetingParticipant("member", meeting.id, "current-user", "Member", "owner", "left", "admitted")
        private val account = RepositoryState(profiles = listOf(ServerProfile("fixture", "https://fixture.example.test")), selectedProfileId = "fixture", session = AccountSession(User("current-user", "member@example.test", "Original name"), Capabilities(), true))
        private val ready = MeetingsUiState(upcoming = MeetingsLoad(MeetingPage(emptyList(), null)), active = MeetingsLoad(MeetingPage(emptyList(), null)), list = MeetingsLoad(MeetingPage(emptyList(), null)), listView = MeetingsView.UPCOMING, zone = ZoneId.of("Europe/Moscow"))
        private val screenshotState = ready.copy(
            listView = MeetingsView.UPCOMING,
            list = MeetingsLoad(MeetingPage(listOf(
                meeting.copy(id = "demo-planning", title = "Дизайн-синхронизация", ownerId = "another-user", status = "scheduled", scheduledAt = Instant.parse("2026-10-12T07:00:00Z"), plannedDurationMin = 45, participantCount = 5),
                meeting.copy(id = "demo-review", title = "Обсуждение новой версии", status = "scheduled", scheduledAt = Instant.parse("2026-10-12T10:30:00Z"), plannedDurationMin = 30, participantCount = 8),
                meeting.copy(id = "demo-team", title = "Планы на неделю", status = "scheduled", scheduledAt = Instant.parse("2026-10-13T08:00:00Z"), plannedDurationMin = 30, participantCount = 4),
                meeting.copy(id = "demo-room", title = "Комната команды", status = "created", participantCount = 5),
            ), null)),
            calendarMonth = YearMonth.of(2026, 10), calendarDay = LocalDate.of(2026, 10, 12),
            calendarFeeds = MeetingsView.entries.associateWith { view -> MeetingsLoad(MeetingPage(if (view == MeetingsView.UPCOMING) listOf(
                meeting.copy(id = "demo-calendar-1", title = "Планирование недели", status = "scheduled", scheduledAt = Instant.parse("2026-10-12T07:00:00Z"), plannedDurationMin = 45),
                meeting.copy(id = "demo-calendar-2", title = "Обсуждение дизайна", status = "scheduled", scheduledAt = Instant.parse("2026-10-12T10:00:00Z"), plannedDurationMin = 30),
                meeting.copy(id = "demo-calendar-3", title = "Встреча команды", status = "scheduled", scheduledAt = Instant.parse("2026-10-12T13:00:00Z"), plannedDurationMin = 60),
            ) else emptyList(), null)) },
        )
        private fun detailState(meeting: Meeting) = ready.copy(detailId = meeting.id, detail = MeetingsLoad(meeting), self = MeetingsLoad(member))
    }
}
