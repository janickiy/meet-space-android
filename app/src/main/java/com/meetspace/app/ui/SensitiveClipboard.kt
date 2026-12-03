package com.meetspace.app.ui

import android.content.ClipDescription
import android.os.PersistableBundle
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.Clipboard
import androidx.compose.ui.platform.LocalClipboard

@Composable
internal fun rememberSensitiveClipboard(): Clipboard {
    val clipboard = LocalClipboard.current
    return remember(clipboard) {
        object : Clipboard by clipboard {
            override suspend fun setClipEntry(clipEntry: ClipEntry?) {
                clipEntry?.clipData?.description?.let { description ->
                    // Android 13+ can hide the system clipboard preview. Paste still works.
                    description.extras = PersistableBundle().apply {
                        description.extras?.let(::putAll)
                        putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true)
                    }
                }
                clipboard.setClipEntry(clipEntry)
            }
        }
    }
}

@Composable
internal fun SensitiveSelectionContainer(modifier: Modifier = Modifier, content: @Composable () -> Unit) {
    val clipboard = rememberSensitiveClipboard()
    CompositionLocalProvider(LocalClipboard provides clipboard) {
        SelectionContainer(modifier, content)
    }
}
