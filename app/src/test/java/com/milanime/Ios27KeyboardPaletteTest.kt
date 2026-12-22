package com.milanime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** iOS 27 系统键盘实测色号落地：深/浅色面板、键帽、候选文字、分隔线、胶囊与系统蓝。 */
class Ios27KeyboardPaletteTest {
    @Test fun measuredDarkAndLightColorsMatchSpec() {
        assertEquals(0xFF222223.toInt(), KeyboardPalette.DARK_PLATTER)
        assertEquals(0xFF1C1C1E.toInt(), KeyboardPalette.DARK_KEY_FILL)
        assertEquals(0xFF3A3A3C.toInt(), KeyboardPalette.DARK_KEY_PRESSED)
        assertEquals(0xFFA3A3A4.toInt(), KeyboardPalette.DARK_CANDIDATE_TEXT)
        assertEquals(0xFF323235.toInt(), KeyboardPalette.DARK_DIVIDER)
        assertEquals(0xFF737373.toInt(), KeyboardPalette.DARK_PREDICTION_CAPSULE)

        assertEquals(0xFFE2E3E8.toInt(), KeyboardPalette.LIGHT_PLATTER)
        assertEquals(0xFFFFFFFF.toInt(), KeyboardPalette.LIGHT_KEY_FILL)
        assertEquals(0xFFD8DCE4.toInt(), KeyboardPalette.LIGHT_KEY_PRESSED)
        assertEquals(0xFF4A4A4C.toInt(), KeyboardPalette.LIGHT_CANDIDATE_TEXT)
        assertEquals(0xFFD3D4D9.toInt(), KeyboardPalette.LIGHT_DIVIDER)
        assertEquals(0xFFEBEDF0.toInt(), KeyboardPalette.LIGHT_PREDICTION_CAPSULE)

        assertEquals(0xFF007AFF.toInt(), KeyboardPalette.SYSTEM_ACTION_BLUE)
    }

    @Test fun panelAndKeyboardSurfacesUseMeasuredPalette() {
        assertEquals(KeyboardPalette.DARK_PLATTER and 0xFFFFFF, GlassSettingsPolicy.DARK_BASE_RGB)
        assertEquals(KeyboardPalette.LIGHT_PLATTER and 0xFFFFFF, GlassSettingsPolicy.LIGHT_BASE_RGB)
        val keyboard = File("src/main/java/com/milanime/KeyboardView.kt").readText()
        val bar = File("src/main/java/com/milanime/CandidateBar.kt").readText()
        val service = File("src/main/java/com/milanime/ImeService.kt").readText()
        assertTrue(keyboard.contains("KeyboardPalette.DARK_PLATTER"))
        assertTrue(keyboard.contains("KeyboardPalette.DARK_KEY_FILL"))
        assertTrue(keyboard.contains("KeyboardPalette.DARK_KEY_PRESSED"))
        assertTrue(keyboard.contains("KeyboardPalette.SYSTEM_ACTION_BLUE"))
        assertTrue(keyboard.contains("KeyboardPalette.LIGHT_KEY_PRESSED"))
        assertTrue(bar.contains("KeyboardPalette.DARK_CANDIDATE_TEXT"))
        assertTrue(bar.contains("KeyboardPalette.DARK_DIVIDER"))
        assertTrue(bar.contains("KeyboardPalette.LIGHT_CANDIDATE_TEXT"))
        assertTrue(bar.contains("KeyboardPalette.LIGHT_DIVIDER"))
        assertTrue(service.contains("KeyboardPalette.LIGHT_PLATTER_RGB"))
    }
}
