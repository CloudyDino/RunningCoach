package com.runningcoach.ui.theme

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Words in a tone stay readable in light mode, while data keeps its bright colour (DESIGN.md "Colour"). */
class ThemeContrastTest {
    private fun contrast(
        a: Color,
        b: Color,
    ): Double {
        val (light, dark) = listOf(a.luminance() + 0.05, b.luminance() + 0.05).sortedDescending()
        return light / dark
    }

    @Test
    fun `light text roles and the error colour are at least 4_5 to 1 on every light surface`() {
        val surfaces = listOf(LightScheme.background, LightScheme.surface, LightScheme.surfaceContainerLow, LightExtended.sidebar)
        for (text in listOf(LightExtended.attentionText, LightExtended.successText, LightScheme.error)) {
            for (surface in surfaces) assertTrue(contrast(text, surface) >= TEXT_CONTRAST, "$text on $surface: ${contrast(text, surface)}")
        }
    }

    @Test
    fun `the text roles keep their hue's role, and in dark they are the bright colours themselves`() {
        assertEquals(DarkExtended.attention, DarkExtended.attentionText)
        assertEquals(DarkExtended.success, DarkExtended.successText)
        // The bright light amber and green are for data; as words they would fall short.
        assertTrue(contrast(LightExtended.attention, LightScheme.surface) < TEXT_CONTRAST)
        assertTrue(contrast(LightExtended.success, LightScheme.surface) < TEXT_CONTRAST)
    }

    private companion object {
        const val TEXT_CONTRAST = 4.5
    }
}
