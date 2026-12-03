package com.meetspace.app.ui

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.Box
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.flow.StateFlow
import kotlin.math.log10

internal val SpeakingGreen = Color(0xFF38C976)
internal val SpeakingBackground = Color(0xFF173E2C)
internal val SpeakingForeground = Color(0xFFE4FFEF)

/** Logarithmic meter height, from quiet speech to a strong voice; never changes audio gain. */
internal fun microphoneFillFraction(rms: Float): Float {
    if (!rms.isFinite() || rms < .012f) return 0f
    return ((log10(rms) - log10(.012f)) / (log10(.25f) - log10(.012f))).coerceIn(0f, 1f)
}

/** Only the capsule fills from bottom to top. The outline, button background and opacity stay fixed. */
@Composable
internal fun MicrophoneLevelIcon(rms: Float, enabled: Boolean, tint: Color, contentDescription: String?,
    modifier: Modifier = Modifier, liveLevel: StateFlow<Float>? = null) {
    // Drop the animated value on mute/disconnect so re-enabling cannot revive old levels.
    val fill: () -> Float = when {
        !enabled -> remember { { 0f } }
        liveLevel != null -> {
            val level = liveLevel.collectAsStateWithLifecycle()
            remember(level) { { microphoneFillFraction(level.value) } }
        }
        else -> {
            val target = microphoneFillFraction(rms)
            val intensity = animateFloatAsState(target,
                animationSpec = tween(if (target > 0f) 80 else 140, easing = LinearEasing), label = "microphone-level")
            remember(intensity) { { intensity.value } }
        }
    }
    MicrophoneFillIcon(fill, tint, contentDescription, modifier)
}

@Composable
internal fun MicrophoneFillIcon(fill: () -> Float, tint: Color, contentDescription: String?, modifier: Modifier = Modifier) {
    Box(modifier) {
        Icon(CallIcons.Mic, contentDescription, Modifier.matchParentSize(), tint = tint)
        Icon(CallIcons.MicFill, null, Modifier.matchParentSize().drawWithContent {
            val fraction = fill()
            if (fraction > 0f) clipRect(top = size.height * (15f - 13f * fraction) / 24f) { this@drawWithContent.drawContent() }
        }, tint = SpeakingGreen)
    }
}

/** Sample the same peak as the microphone glyph during draw, leaving tile layout undisturbed. */
internal fun Modifier.remoteSpeakingBorder(baseColor: Color, corner: Dp, fill: () -> Float): Modifier = drawWithContent {
    drawContent()
    val fraction = fill()
    val width = (1.dp + fraction.dp).toPx()
    if (size.width > width && size.height > width) {
        val inset = width / 2f
        val color = if (fraction > 0f) lerp(baseColor, SpeakingGreen, .5f + .5f * fraction) else baseColor
        drawRoundRect(
            color, topLeft = Offset(inset, inset), size = Size(size.width - width, size.height - width),
            cornerRadius = CornerRadius((corner.toPx() - inset).coerceAtLeast(0f)), style = Stroke(width),
        )
    }
}

internal fun Modifier.speakingStatus(active: Boolean): Modifier = semantics {
    stateDescription = if (active) "Говорит" else "Не говорит"
}
