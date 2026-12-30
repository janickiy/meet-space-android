package com.meetspace.app

import android.os.Build
import android.os.Bundle
import android.content.Intent
import android.media.AudioManager
import android.net.ConnectivityManager
import android.net.Network
import android.os.Handler
import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.CompositionLocalProvider
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.dp
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.key
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import androidx.compose.ui.graphics.luminance
import androidx.core.view.WindowCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.meetspace.app.ui.GuestMeetingLobby
import com.meetspace.app.ui.FoundationUi
import com.meetspace.app.ui.FoundationScreen
import com.meetspace.app.ui.SshWizardUi
import com.meetspace.app.ui.InstallerUi
import com.meetspace.app.ui.HomeDashboard
import com.meetspace.app.ui.WorkspaceTab
import com.meetspace.app.ui.ProfileWorkspace
import com.meetspace.app.ui.MeetingsWorkspace
import com.meetspace.app.ui.NotificationBell
import com.meetspace.app.ui.NotificationCenter
import com.meetspace.app.ui.NotificationFilter
import com.meetspace.core.model.InboxNotification
import kotlin.math.roundToInt
import com.meetspace.core.media.CallPhase
import com.meetspace.core.designsystem.MeetSpaceTheme

class MainActivity : ComponentActivity() {
    // Default-network callbacks may replace the active network without an intervening loss.
    private suspend fun observeMessagingNetwork(model: MessagingViewModel) {
        val manager = getSystemService(ConnectivityManager::class.java)
        var listening = true
        var current: Network? = null
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                if (!listening || network == current) return
                current = network
                model.defaultNetworkChanged(available = true)
            }

            override fun onLost(network: Network) {
                if (!listening || network != current) return
                current = null
                model.defaultNetworkChanged(available = false)
            }
        }
        val registered = try {
            manager?.registerDefaultNetworkCallback(callback, Handler(Looper.getMainLooper()))
            manager != null
        } catch (_: RuntimeException) {
            // When Android refuses registration, keep the transport's own retries.
            false
        }
        try {
            if (registered) current = manager?.activeNetwork
            model.defaultNetworkChanged(available = !registered || current != null)
            model.foreground(true)
            awaitCancellation()
        } finally {
            listening = false
            model.foreground(false)
            if (registered) manager?.unregisterNetworkCallback(callback)
        }
    }

    private val openInbox = MutableStateFlow(false)
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (intent.action == MessagingNotifications.OPEN_INBOX) openInbox.value = true
    }
    override fun onStop() {
        if (!isChangingConfigurations) (application as MeetSpaceApplication).callEngine.pauseDevices()
        super.onStop()
    }
    override fun onDestroy() {
        if (isFinishing) (application as MeetSpaceApplication).callEngine.leave()
        super.onDestroy()
    }
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) setRecentsScreenshotEnabled(false)
        enableEdgeToEdge()
        val meetSpace = application as MeetSpaceApplication
        val repository = meetSpace.repository
        if (intent.action == MessagingNotifications.OPEN_INBOX) openInbox.value = true
        setContent {
            val model: FoundationViewModel = viewModel(factory = FoundationViewModel.Factory(repository, meetSpace.pushController::beforeIdentityChange))
            val state = model.state.collectAsStateWithLifecycle().value
            val recordingsModel: RecordingsViewModel = viewModel(factory = RecordingsViewModel.Factory(repository, meetSpace.meetingsRepository, meetSpace.recordingsRepository))
            val recordingsVisibility = remember(recordingsModel) {
                recordingsModel.state.map { it.visible }.distinctUntilChanged()
            }
            val initialRecordingsVisible = remember(recordingsModel) { recordingsModel.state.value.visible }
            val recordingsVisible = recordingsVisibility.collectAsStateWithLifecycle(initialRecordingsVisible).value
            val foundationHolder = rememberSaveableStateHolder()
            val messagingModel: MessagingViewModel = viewModel(factory = MessagingViewModel.Factory(
                repository, meetSpace.messagingRepository, meetSpace.outgoingMessageStore, meetSpace.hiddenChatMessages,
            ))
            val session = state.repository.session
            val selected = state.repository.selectedProfile
            if (session != null && session.guestMeeting == null && selected != null)
                com.meetspace.app.ui.MaintainDevice(selected.origin, session.user.id, messagingModel::refresh)
            val meetingsModel: MeetingsViewModel = viewModel(factory = MeetingsViewModel.Factory(
                repository, meetSpace.meetingsRepository, meetSpace.messagingRepository, messagingModel::refreshFolders,
            ))
            val messagingState = messagingModel.state.collectAsStateWithLifecycle().value
            val directCalls: DirectCallViewModel = viewModel(factory = DirectCallViewModel.Factory(repository, meetSpace.directCallsRepository, meetSpace.callEngine) {
                !AccountDevicePreferencesStore(meetSpace.getSharedPreferences("account-device-preferences", MODE_PRIVATE)).read().autoMute
            })
            val directSession = directCalls.state.collectAsStateWithLifecycle().value
            DisposableEffect(directSession.incoming && !directSession.ending) {
                val previous = volumeControlStream
                if (directSession.incoming && !directSession.ending) volumeControlStream = AudioManager.STREAM_RING
                onDispose { volumeControlStream = previous }
            }
            IncomingCallRingtone(directSession)
            val requestedInbox = openInbox.collectAsStateWithLifecycle().value
            val meetingsState = meetingsModel.state.collectAsStateWithLifecycle().value
            val callEngine = meetSpace.callEngine
            val callState = callEngine.presentationState.collectAsStateWithLifecycle(
                initialValue = remember(callEngine) { callEngine.state.value.withoutTelemetry() },
            ).value
            val callDiscussion: CallDiscussionViewModel = viewModel(factory = CallDiscussionViewModel.Factory(repository, meetSpace.meetingChatRepository, meetSpace.meetingsRepository, meetSpace.recordingsRepository, meetSpace.outgoingMessageStore))
            val callDetails = callDiscussion.state.collectAsStateWithLifecycle().value
            LaunchedEffect(callState.conferenceId, callState.phase, callState.participantId, callState.participants, callState.discussionRevision, callState.recordingRevision, callState.directCallId) {
                callDiscussion.bind(if (callState.directCallId == null) callState else com.meetspace.core.media.CallState())
            }
            LaunchedEffect(directCalls) {
                lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
                    directCalls.foreground(true)
                    try { awaitCancellation() } finally { directCalls.foreground(false) }
                }
            }
            DisposableEffect(messagingModel, directCalls) {
                messagingModel.onCallEvent(directCalls::event)
                onDispose { messagingModel.onCallEvent(null) }
            }
            LaunchedEffect(directSession.call?.id, directSession.call?.version) {
                if (directSession.call != null) messagingModel.refresh()
            }
            LaunchedEffect(callDiscussion) {
                lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
                    callDiscussion.foreground(true)
                    try { awaitCancellation() } finally { callDiscussion.foreground(false) }
                }
            }
            when (state.screen) {
                FoundationScreen.LOGIN, FoundationScreen.REGISTER, FoundationScreen.INSTALLER -> ProtectCredentialScreen()
                else -> Unit
            }
            val callMinimized = rememberSaveable(callState.conferenceId, state.repository.selectedProfile?.id, state.repository.session?.user?.id) { mutableStateOf(false) }
            val pushState = meetSpace.pushController.state.collectAsStateWithLifecycle().value
            val sshModel: SshWizardViewModel = viewModel(factory = SshWizardViewModel.Factory(meetSpace.sshRepository))
            val installerModel: InstallerViewModel = viewModel(factory = InstallerViewModel.Factory(meetSpace.installerRepository))
            LaunchedEffect(state.screen) {
                if (state.screen != FoundationScreen.INSTALLER) {
                    sshModel.reset()
                    installerModel.detach()
                }
            }
            LaunchedEffect(requestedInbox, state.repository.session?.user?.id, recordingsVisible) {
                // A notification is an explicit navigation request even when Foundation is
                // temporarily outside composition behind the recording/player route.
                if (requestedInbox && state.repository.session != null && recordingsVisible) recordingsModel.close()
            }
            LaunchedEffect(messagingModel) {
                lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
                    observeMessagingNetwork(messagingModel)
                }
            }
            LaunchedEffect(installerModel) {
                lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
                    installerModel.foreground(true)
                    try { awaitCancellation() } finally { installerModel.foreground(false) }
                }
            }
            LaunchedEffect(state.busy, state.repository.selectedProfile?.id, state.repository.session?.user?.id) {
                if (!state.busy) {
                    if (state.repository.session != null && lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) messagingModel.foreground(true)
                    meetSpace.pushController.reconcile()
                }
            }
            val notificationDeliveryIdentity = state.repository.let { current ->
                val origin = current.selectedProfile?.origin
                val user = current.session?.user?.id
                if (current.session?.guestMeeting == null && origin != null && user != null) "$origin|$user" else null
            }
            DisposableEffect(messagingModel, notificationDeliveryIdentity) {
                messagingModel.onNotification { item -> meetSpace.messagingNotifications.show(item, notificationDeliveryIdentity) }
                onDispose { messagingModel.onNotification(null) }
            }
            val avatarScope = listOf(state.repository.selectedProfile?.id, state.repository.selectedProfile?.origin,
                state.repository.session?.user?.id).joinToString("|")
            val avatarEditor = viewModel<AvatarEditorViewModel>()
            SideEffect { avatarEditor.bindAccount(avatarScope.takeIf { state.repository.session != null }) }
            val avatarLoader = remember(avatarScope) {
                AvatarImageLoader(user = repository::userAvatar, group = meetSpace.messagingRepository::groupAvatar,
                    isCurrent = {
                        val current = repository.state.value
                        current.session != null && listOf(current.selectedProfile?.id, current.selectedProfile?.origin,
                            current.session?.user?.id).joinToString("|") == avatarScope
                    })
            }
            DisposableEffect(avatarLoader) { onDispose { avatarLoader.close() } }
            CompositionLocalProvider(LocalAvatarImages provides avatarLoader) {
            MeetSpaceTheme(themeMode = state.repository.theme) {
                val meetingVisible = callState.visible && callState.directCallId == null
                val darkCallCanvas = directSession.visible || meetingVisible && !callMinimized.value && callState.phase !in setOf(CallPhase.PREJOIN, CallPhase.FAILED)
                val lightBars = !darkCallCanvas && MaterialTheme.colorScheme.background.luminance() > 0.5f
                SideEffect {
                    WindowCompat.getInsetsController(window, window.decorView).apply {
                        isAppearanceLightStatusBars = lightBars
                        isAppearanceLightNavigationBars = lightBars
                    }
                }
                val authIdentity = state.repository.selectedProfile?.id to state.repository.session?.user?.id
                val lastIdentity = remember { mutableStateOf(authIdentity) }
                val accountChangeMessage = remember(authIdentity) { mutableStateOf<String?>(null) }
                val changeAccount: (() -> Unit) -> Unit = { action ->
                    when {
                        directCalls.state.value.active ->
                            accountChangeMessage.value = "Сначала завершите личный звонок, чтобы изменить аккаунт."
                        meetSpace.callEngine.state.value.visible ->
                            accountChangeMessage.value = "Сначала завершите встречу, чтобы изменить аккаунт."
                        else -> action()
                    }
                }
                val newChatRequested = remember(authIdentity) { mutableStateOf(false) }
                val foldersRequested = remember(authIdentity) { mutableStateOf(false) }
                val callsSearchVisible = remember(authIdentity) { mutableStateOf(false) }
                val workspaceRequest = rememberSaveable(authIdentity) { mutableStateOf<WorkspaceTab?>(null) }
                val activeWorkspace = remember(authIdentity) { mutableStateOf(WorkspaceTab.CALLS) }
                val notificationScope = listOf(state.repository.selectedProfile?.id, state.repository.selectedProfile?.origin, state.repository.session?.user?.id)
                val notificationPanel = remember(notificationScope) { mutableStateOf(false) }
                val notificationAnchor = remember(notificationScope) { mutableStateOf<IntRect?>(null) }
                val profileSectionRequest = remember(notificationScope) { mutableStateOf<String?>(null) }
                val legacyNotificationSettings = remember(notificationScope) { mutableStateOf(false) }
                val notificationConversationRequest = remember(notificationScope) { mutableStateOf(0) }
                val showNotifications: () -> Unit = {
                    if (messagingModel.state.value.notificationFilter != NotificationFilter.ALL) messagingModel.actions.notificationFilter(NotificationFilter.ALL)
                    else messagingModel.loadNotifications()
                    notificationPanel.value = true
                }
                val notificationUnread = messagingState.notificationUnread
                val conversations = messagingState.conversations.data
                val hasUnreadChats = remember(conversations) { conversations.orEmpty().any { it.unreadCount > 0 } }
                val notificationBell: @androidx.compose.runtime.Composable () -> Unit = {
                    NotificationBell(notificationUnread, notificationPanel.value, showNotifications,
                        Modifier.onGloballyPositioned { coordinates ->
                            val bounds = coordinates.boundsInWindow()
                            notificationAnchor.value = IntRect(bounds.left.roundToInt(), bounds.top.roundToInt(), bounds.right.roundToInt(), bounds.bottom.roundToInt())
                        })
                }
                val openNotification: (InboxNotification) -> Unit = { item ->
                    messagingModel.readNotification(item.id)
                    item.destination()?.let { destination ->
                        notificationPanel.value = false
                        when (destination) {
                            is NotificationDestination.Meeting -> { meetingsModel.open(destination.id); workspaceRequest.value = WorkspaceTab.CALLS }
                            is NotificationDestination.Conversation -> {
                                notificationConversationRequest.value++
                                messagingModel.open(destination.id)
                                destination.messageId?.let(messagingModel::focusMessage)
                                workspaceRequest.value = WorkspaceTab.MESSAGES
                            }
                            is NotificationDestination.Recording -> recordingsModel.openNotification(destination.meetingId, destination.recordingId, destination.summary)
                        }
                    }
                }
                val foundationVisible = !directSession.visible && !(meetingVisible && !callMinimized.value) && !recordingsVisible &&
                    state.screen == FoundationScreen.WORKSPACE && state.repository.session?.user != null && state.repository.session?.guestMeeting == null
                LaunchedEffect(requestedInbox, foundationVisible, notificationScope) {
                    if (requestedInbox && foundationVisible) {
                        notificationAnchor.value = null
                        showNotifications()
                        openInbox.value = false
                        if (intent.action == MessagingNotifications.OPEN_INBOX) setIntent(Intent(intent).setAction(null))
                    }
                }
                val personalBannerVisible = directSession.active && directSession.minimized &&
                    (activeWorkspace.value != WorkspaceTab.MESSAGES || messagingState.selectedId != directSession.call?.conversationId || recordingsVisible)
                LaunchedEffect(authIdentity) {
                    if (lastIdentity.value != authIdentity && callState.visible) meetSpace.callEngine.leave(updateMembership = false)
                    if (lastIdentity.value != authIdentity) meetSpace.messagingNotifications.clear()
                    lastIdentity.value = authIdentity
                }
                Column(Modifier.fillMaxSize()) {
                if (personalBannerVisible) Surface(color = Color(0xFF21304A), contentColor = Color.White,
                    modifier = Modifier.windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal))) {
                    TextButton(onClick = directCalls::resume, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("return-to-personal-call")) {
                        Text("${if (directSession.incoming) "Входящий звонок" else "Вернуться к звонку"} · ${directSession.peer?.displayName.orEmpty()}", color = Color(0xFFBDD0F7), maxLines = 1)
                    }
                }
                if (meetingVisible && callMinimized.value) Surface(color = Color(0xFF1E2838), contentColor = Color.White,
                    modifier = Modifier.windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal))) {
                    TextButton(onClick = { callMinimized.value = false }, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("return-to-active-call")) {
                        Text("Вернуться к встрече · ${callState.title}", color = Color(0xFFB5CAFF), maxLines = 1)
                    }
                }
                Box(Modifier.fillMaxWidth().weight(1f).then(if (meetingVisible && callMinimized.value || personalBannerVisible) Modifier.consumeWindowInsets(WindowInsets.safeDrawing.only(WindowInsetsSides.Top)) else Modifier)) {
                if (directSession.visible) PersonalCallHost(directCalls, directSession, meetSpace.callEngine, callState,
                    selfName = state.repository.session?.user?.displayLabel.orEmpty(), minimize = {
                        directCalls.minimize(); directSession.call?.conversationId?.let(messagingModel::open)
                        if (meetingVisible) callMinimized.value = true
                        recordingsModel.close(); workspaceRequest.value = WorkspaceTab.MESSAGES
                    })
                else if (meetingVisible && !callMinimized.value) MeetingCallHost(meetSpace.callEngine, callState, callDiscussion, callDetails,
                    authScope = listOf(state.repository.selectedProfile?.id, state.repository.selectedProfile?.origin, state.repository.session?.user?.id).joinToString("|"),
                    profileLabel = state.repository.session?.user?.displayLabel.orEmpty(),
                    profileUser = state.repository.session?.user,
                    onWorkspaceTab = if (state.repository.session?.guestMeeting != null) null else { tab ->
                        callDiscussion.actions.open(null)
                        recordingsModel.close()
                        if (tab == WorkspaceTab.CALLS) meetingsModel.closeDetail()
                        callMinimized.value = true
                        workspaceRequest.value = tab
                    })
                else if (recordingsVisible) RecordingsHost(recordingsModel, onWorkspaceTab = { recordingsModel.close(); workspaceRequest.value = it }, profileLabel = state.repository.session?.user?.displayLabel.orEmpty(), profileUser = state.repository.session?.user)
                else if (state.repository.session?.guestMeeting != null) GuestMeetingLobby(state,
                    join = { state.repository.session?.guestMeeting?.let(meetSpace.callEngine::prepare) }, refresh = model::refreshGuest, leave = model::logout)
                else foundationHolder.SaveableStateProvider("foundation") { FoundationUi(
                    state = state,
                    onConnect = { origin -> changeAccount {
                        recordingsModel.close(); meetingsModel.suspendWork(); messagingModel.suspendWork(); model.connect(origin)
                    } },
                    onSelectProfile = { id -> changeAccount {
                        recordingsModel.close(); meetingsModel.suspendWork(); messagingModel.suspendWork(); model.selectProfile(id)
                    } },
                    onRemoveProfile = { id ->
                        if (id == repository.state.value.selectedProfileId) changeAccount {
                            recordingsModel.close(); meetingsModel.suspendWork(); messagingModel.suspendWork(); model.removeProfile(id)
                        } else model.removeProfile(id)
                    },
                    onLogin = { email, password -> recordingsModel.close(); meetingsModel.suspendWork(); messagingModel.suspendWork(); model.login(email, password) },
                    onRegister = model::register, onGuest = model::joinGuest,
                    onLogout = { recordingsModel.close(); meetingsModel.suspendWork(); messagingModel.suspendWork(); meetSpace.messagingNotifications.clear(); model.logout() },
                    onTheme = model::theme,
                    onNavigate = model::navigate,
                    onClearMessage = model::clearMessage,
                    onNotifications = showNotifications,
                    unreadCount = notificationUnread.coerceIn(0, 99).toInt(),
                    messageThreadOpen = messagingState.selectedId != null,
                    hasUnreadChats = hasUnreadChats,
                    requestedWorkspaceTab = workspaceRequest.value,
                    consumeWorkspaceTab = { workspaceRequest.value = null },
                    onCallsSearch = { callsSearchVisible.value = !callsSearchVisible.value },
                    workspaceContent = { tab, onTab ->
                        key(state.repository.selectedProfile?.id, state.repository.selectedProfile?.origin, state.repository.session?.user?.id) {
                            LaunchedEffect(tab) {
                                activeWorkspace.value = tab
                                if (tab != WorkspaceTab.PROFILE) profileSectionRequest.value = null
                                if (tab == com.meetspace.app.ui.WorkspaceTab.HOME) {
                                    messagingModel.activate()
                                    val current = messagingModel.state.value
                                    if (current.selectedFolderId != null) messagingModel.filter(current.filter)
                                }
                            }
                            DisposableEffect(tab) {
                                messagingModel.workspaceVisible(tab == com.meetspace.app.ui.WorkspaceTab.MESSAGES)
                                onDispose { messagingModel.workspaceVisible(false) }
                            }
                            if (tab == com.meetspace.app.ui.WorkspaceTab.MESSAGES) MessagingHost(messagingModel, messagingState, meetSpace.pushController, pushState,
                                listOf(state.repository.selectedProfile?.origin, state.repository.session?.user?.id).joinToString("|"),
                                openMeeting = { id -> meetingsModel.open(id); onTab(com.meetspace.app.ui.WorkspaceTab.CALLS) },
                                serverOrigin = state.repository.selectedProfile?.origin,
                                onStartCall = messagingState.detail.data?.takeIf { it.type == "direct" }?.peer?.let { peer -> { directCalls.start(peer) } },
                                personalCall = directSession.takeIf { it.active && it.call?.conversationId == messagingState.selectedId },
                                onResumeCall = directCalls::resume,
                                notificationBell = notificationBell, onNotifications = showNotifications, openNotification = openNotification,
                                conversationNavigationRevision = notificationConversationRequest.value,
                                inboxRequested = legacyNotificationSettings.value, consumeInbox = { legacyNotificationSettings.value = false },
                                newChatRequested = newChatRequested.value, foldersRequested = foldersRequested.value,
                                consumeWorkspaceRequest = { newChatRequested.value = false; foldersRequested.value = false },
                                )
                            else if (tab == com.meetspace.app.ui.WorkspaceTab.PROFILE) SettingsHost(pushState, notificationScope = notificationDeliveryIdentity, content = { settings, settingsActions ->
                                ProfileWorkspace(state.repository, meetingsState, meetingsModel.actions, settings, settingsActions,
                                    busy = state.busy, onTheme = model::theme,
                                    onLogout = { recordingsModel.close(); meetingsModel.suspendWork(); messagingModel.suspendWork(); meetSpace.messagingNotifications.clear(); model.logout() },
                                    onServers = { model.navigate(FoundationScreen.CONNECT) },
                                    onFolders = { foldersRequested.value = true; onTab(com.meetspace.app.ui.WorkspaceTab.MESSAGES) },
                                    messaging = messagingState, messagingActions = messagingModel.actions,
                                    onServerAddress = { origin -> changeAccount {
                                        recordingsModel.close(); meetingsModel.suspendWork(); messagingModel.suspendWork(); model.connect(origin)
                                    } },
                                    onSelectAccount = { id -> changeAccount { model.selectProfile(id) } },
                                    initialSection = profileSectionRequest.value ?: state.accountSection, registeredAccountEmail = state.accountCreatedEmail,
                                    onManagePush = { legacyNotificationSettings.value = true; workspaceRequest.value = WorkspaceTab.MESSAGES },
                                    onAddAccount = { url, email, password, name, confirmation -> changeAccount { model.addAccount(url, email, password, name, confirmation) } },
                                    onDeleteAccount = { password -> changeAccount { model.deleteAccount(password) } })
                            }) { showNotifications() }
                            else {
                                MeetingsWorkspace(tab, meetingsState, state.repository, meetingsModel.actions.copy(call = { meeting ->
                                    if (directSession.active) { directCalls.resume(); directCalls.message("Сначала завершите личный звонок, чтобы подключиться к встрече.") }
                                    else if (callState.visible) {
                                        callMinimized.value = false
                                        if (callState.conferenceId != meeting.id) meetSpace.callEngine.message("Сначала завершите текущую встречу, чтобы подключиться к другой.")
                                    }
                                    else meetSpace.callEngine.prepare(meeting)
                                }, recordings = recordingsModel::show), onTab,
                                    callsSearchVisible = callsSearchVisible.value,
                                    notificationBell = notificationBell,
                                    onFolders = { foldersRequested.value = true; onTab(com.meetspace.app.ui.WorkspaceTab.MESSAGES) },
                                    homeContent = { create, schedule, join ->
                                        HomeDashboard(state.repository, messagingState, messagingModel.actions,
                                            meetingsState.actionBusy, meetingsState.actionBusy || meetingsState.creationUncertain,
                                            onCreate = create,
                                            onNewChat = { newChatRequested.value = true; onTab(com.meetspace.app.ui.WorkspaceTab.MESSAGES) },
                                            onJoin = join, onSchedule = schedule,
                                            onOpenChat = { id -> messagingModel.open(id); onTab(com.meetspace.app.ui.WorkspaceTab.MESSAGES) },
                                            onFolders = { foldersRequested.value = true; onTab(com.meetspace.app.ui.WorkspaceTab.MESSAGES) },
                                            onProfile = { onTab(com.meetspace.app.ui.WorkspaceTab.PROFILE) })
                                    })
                            }
                        }
                    },
                    installerContent = {
                        val installState = installerModel.state.collectAsStateWithLifecycle().value
                        if (installState.active) InstallerUi(
                            state = installState,
                            onImportKey = { uri -> installerModel.importKey { contentResolver.openInputStream(uri) } },
                            onAuthenticate = installerModel::authenticate, onApply = installerModel::apply,
                            onControl = installerModel::control, onDetach = installerModel::detach,
                            onReconnect = installerModel::reconnect, onForgetCompleted = installerModel::forgetCompleted,
                            onRefreshPlan = installerModel::refreshMissingPlan,
                            onEditOptions = installerModel::editOptions,
                            onConnect = { origin -> installerModel.detach(); sshModel.reset(); model.navigate(FoundationScreen.CONNECT); model.connect(origin) },
                            onCreateAccount = { origin -> installerModel.detach(); sshModel.reset(); model.navigate(FoundationScreen.CONNECT); model.connectForRegistration(origin) },
                        ) else {
                            val sshState = sshModel.state.collectAsStateWithLifecycle().value
                            SshWizardUi(
                                state = sshState,
                                onProbe = sshModel::probe,
                                onConfirmTrust = sshModel::confirmTrust,
                                onForgetTrust = sshModel::forgetTrust,
                                onImportKey = { uri -> sshModel.importPrivateKey { contentResolver.openInputStream(uri) } },
                                onClearKey = sshModel::clearImportedKey,
                                onPasswordPreflight = sshModel::preflightPassword,
                                onKeyPreflight = sshModel::preflightKey,
                                onReuseAccess = sshModel::retryPreflight,
                                onCancel = sshModel::cancelOperation,
                                onBack = sshModel::back,
                                onExit = { sshModel.reset(); model.navigate(FoundationScreen.WELCOME) },
                                onClearMessage = sshModel::clearMessage,
                                onInstall = if (installState.pending != null) null else sshState.request?.let { request -> {
                                    installerModel.start(request.endpoint, request.domain, sshModel.takeInstallationAccess())
                                } },
                                onReconnectInstall = if (installState.pending != null) installerModel::reconnect else null,
                            )
                        }
                    },
                ) }
                }
                }
                if (notificationPanel.value && foundationVisible) {
                    NotificationCenter(messagingState, messagingModel.actions.copy(openNotification = openNotification),
                        onDismiss = { notificationPanel.value = false },
                        onSettings = {
                            notificationPanel.value = false
                            profileSectionRequest.value = "notifications"
                            workspaceRequest.value = WorkspaceTab.PROFILE
                        }, anchorBounds = notificationAnchor.value,
                        meetingTitles = (meetingsState.list.data?.items.orEmpty() + meetingsState.upcoming.data?.items.orEmpty() +
                            meetingsState.active.data?.items.orEmpty() + listOfNotNull(meetingsState.detail.data)).associate { it.id to it.title })
                }
                accountChangeMessage.value?.let { message ->
                    AlertDialog(
                        onDismissRequest = { accountChangeMessage.value = null },
                        title = { Text("Настройки аккаунта") }, text = { Text(message) },
                        confirmButton = { TextButton(onClick = { accountChangeMessage.value = null }) { Text("Понятно") } },
                    )
                }
                if (!directSession.visible && directSession.error != null) AlertDialog(onDismissRequest = directCalls::clearMessage,
                    title = { Text("Личный звонок") }, text = { Text(directSession.error) },
                    confirmButton = { TextButton(onClick = directCalls::clearMessage) { Text("Понятно") } })
            }
            }
        }
    }
}
