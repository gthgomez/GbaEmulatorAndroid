package com.gba.emulator.shell.ui

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.luminance
import org.junit.Assert.assertTrue
import org.junit.Test

class ControlContrastTest {
    private fun requireContrast(ink: Color, background: Color, minimum: Float) {
        val a = ink.luminance()
        val b = background.luminance()
        val ratio = (maxOf(a, b) + 0.05f) / (minOf(a, b) + 0.05f)
        assertTrue("$ink on $background has ratio $ratio (minimum $minimum)", ratio >= minimum)
    }

    @Test
    fun menuActionsAndButtonOutlinesStandOutAcrossShellThemes() {
        for (theme in listOf(FlowframeColorSchemes.light, FlowframeColorSchemes.dark, FlowframeColorSchemes.highContrastLight)) {
            requireContrast(theme.onPrimary, theme.primary, 4.5f)
            for (background in listOf(theme.surface, theme.background, theme.surfaceVariant)) {
                requireContrast(theme.primary, background, 4.5f)
                requireContrast(theme.outline, background, 3f)
            }
        }
    }

    @Test
    fun idleKeyLegendsRemainReadableOverWhiteFramesAtEveryOpacity() {
        // White is the worst-case frame for a light legend on a translucent dark key.
        for (percent in 35..100) {
            val opacity = percent / 100f
            val key = FlowframeColors.DarkSurface.copy(alpha = opacity).compositeOver(Color.White)
            requireContrast(Color.White, legendBacking(opacity).compositeOver(key), 4.5f)
            if (opacity >= 0.7f) assertTrue(legendBacking(opacity).alpha == 0f)
        }
    }
}
