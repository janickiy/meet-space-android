package com.meetspace.app

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.vector.VectorPath
import androidx.compose.ui.unit.dp
import com.meetspace.app.ui.*
import org.junit.Assert.*
import org.junit.Test

class WorkspaceIconsTest {
    @Test fun outlineSetsKeepTheirGeometryAndToolbarMirroring() {
        val icons = listOf(CallIcons.Mic, ChatMessageIcons.Download, MeetingIcons.Filters,
            RecordingIcons.Grid, OnboardingIcons.Server, WorkspaceHeaderIcons.Back, WorkspaceHeaderIcons.Bell)
        for (icon in icons) {
            assertEquals(24.dp, icon.defaultWidth)
            assertEquals(24.dp, icon.defaultHeight)
            assertEquals(24f, icon.viewportWidth, 0f)
            assertEquals(24f, icon.viewportHeight, 0f)
            assertEquals(icon === WorkspaceHeaderIcons.Back, icon.autoMirror)
            val width = if (icon === WorkspaceHeaderIcons.Back || icon === WorkspaceHeaderIcons.Bell) 1.8f else 1.75f
            assertTrue(icon.root.size > 0)
            for (index in 0 until icon.root.size) {
                val path = icon.root[index] as VectorPath
                assertNull(path.fill)
                assertEquals(SolidColor(Color.Black), path.stroke)
                assertEquals(width, path.strokeLineWidth, 0f)
                assertEquals(StrokeCap.Round, path.strokeLineCap)
                assertEquals(StrokeJoin.Round, path.strokeLineJoin)
                assertTrue(path.pathData.isNotEmpty())
            }
        }
    }

    @Test fun microphoneLevelUsesTheSameCapsuleWithSolidFill() {
        val outline = CallIcons.Mic.root
        val fill = CallIcons.MicFill.root[0] as VectorPath
        assertEquals((outline[outline.size - 1] as VectorPath).pathData, fill.pathData)
        assertEquals(SolidColor(Color.Black), fill.fill)
        assertNull(fill.stroke)
    }
}
