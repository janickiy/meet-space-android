package com.meetspace.app

import android.content.ClipDescription
import android.content.ClipboardManager
import androidx.activity.ComponentActivity
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.Clipboard
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import com.meetspace.app.ui.CallShareDialog
import com.meetspace.app.ui.MeetingLinkInvitationDialog
import com.meetspace.app.ui.MessageActionsDialog
import com.meetspace.app.ui.MessagingActions
import com.meetspace.core.designsystem.MeetSpaceTheme
import com.meetspace.core.model.ChatMessage
import java.time.Instant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class ClipboardPrivacyTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val invitation = "https://team.example.test/i/synthetic-invitation"
    private val clipboard = object : Clipboard {
        @Volatile var entry: ClipEntry? = null
        override val nativeClipboard: ClipboardManager
            get() = requireNotNull(compose.activity.getSystemService(ClipboardManager::class.java))
        override suspend fun getClipEntry(): ClipEntry? = entry
        override suspend fun setClipEntry(clipEntry: ClipEntry?) { entry = clipEntry }
    }

    @Test fun meetingInvitationCopyKeepsTextAndMarksPreviewSensitive() {
        open { MeetingLinkInvitationDialog("Тестовая встреча", invitation, null, {}) }
        compose.onNodeWithTag("meeting-invite-copy").performScrollTo()
        assertCopy("meeting-invite-copy", invitation)
    }

    @Test fun callInvitationCopyKeepsTextAndMarksPreviewSensitive() {
        open { CallShareDialog("Тестовая встреча", invitation, null, {}) }
        assertCopy("call-share-copy", invitation)
    }

    @Test fun messageCopyKeepsTextAndMarksPreviewSensitive() {
        val message = ChatMessage("message-id", "chat-id", "author-id", "Тестовый автор", "request-id",
            "Тестовый текст", 1, 1, Instant.EPOCH, Instant.EPOCH)
        open {
            MessageActionsDialog(message, own = false, actions = MessagingActions(), delete = {}, forward = {},
                select = {}, anchor = null, threadStart = 0f, close = {})
        }
        assertCopy("message-copy-${message.id}", message.text)
    }

    private fun open(content: @Composable () -> Unit) {
        compose.setContent {
            CompositionLocalProvider(LocalClipboard provides clipboard) { MeetSpaceTheme(content = content) }
        }
    }

    private fun assertCopy(tag: String, expected: String) {
        compose.onNodeWithTag(tag).performClick()
        compose.waitUntil(5_000) { clipboard.entry != null }
        compose.runOnIdle {
            val data = requireNotNull(clipboard.entry).clipData
            assertEquals(expected, data.getItemAt(0).text)
            assertTrue(data.description.extras?.getBoolean(ClipDescription.EXTRA_IS_SENSITIVE) == true)
        }
    }
}
