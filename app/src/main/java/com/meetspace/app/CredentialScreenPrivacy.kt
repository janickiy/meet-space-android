package com.meetspace.app

import android.app.Activity
import android.content.ContextWrapper
import android.view.WindowManager
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.ui.platform.LocalContext

/** Blocks screenshots and capture of the window while an inline credential screen is visible. */
@Composable
internal fun ProtectCredentialScreen() {
    val context = LocalContext.current
    val activity = generateSequence(context) { (it as? ContextWrapper)?.baseContext }
        .filterIsInstance<Activity>().firstOrNull() ?: return
    val window = activity.window
    DisposableEffect(window) {
        val flag = WindowManager.LayoutParams.FLAG_SECURE
        val ownsFlag = window.attributes.flags and flag == 0
        if (ownsFlag) window.addFlags(flag)
        onDispose { if (ownsFlag) window.clearFlags(flag) }
    }
}
