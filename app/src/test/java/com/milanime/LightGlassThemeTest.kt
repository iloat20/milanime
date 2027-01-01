package com.milanime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** v0.9.273 白天（浅色）透明磨砂键盘：与深色同一套圆角/模糊/柔边/半透明键帽结构。 */
class LightGlassThemeTest {
    private val keyboard = File("src/main/java/com/milanime/KeyboardView.kt").readText()
    private val bar = File("src/main/java/com/milanime/CandidateBar.kt").readText()
    private val appearance = File("src/main/java/com/milanime/ImeAppearanceController.kt").readText()

    @Test fun lightGlassPaletteIsTranslucent() {
        // v0.9.275 对比参考图：键帽约 55% 白半透明、工具栏圆钮同材质、细边为 40% 白玻璃高光边（不再是灰黑描边）
        assertEquals(0x8CFFFFFF.toInt(), KeyboardPalette.LIGHT_GLASS_KEY_FILL)
        assertEquals(0x8CFFFFFF.toInt(), KeyboardPalette.LIGHT_GLASS_TOOL_FILL)
        assertEquals(0x66FFFFFF, KeyboardPalette.LIGHT_GLASS_KEY_STROKE)
        assertTrue((KeyboardPalette.LIGHT_GLASS_KEY_FILL ushr 24) in 1..254)
        assertTrue((KeyboardPalette.LIGHT_GLASS_TOOL_FILL ushr 24) in 1..254)
        assertTrue("浅色柔边应为白色高光三层", KeyboardPalette.LIGHT_GLASS_RIM_OUTER != 0 && KeyboardPalette.LIGHT_GLASS_RIM_MID != 0 && KeyboardPalette.LIGHT_GLASS_RIM_INNER != 0)
    }

    @Test fun lightPanelUsesRoundedTopBlurAndTopOnlyRim() {
        // 透明磨砂下深浅色都强制 19dp 顶部圆角，只有实色回退才听设置项
        assertTrue(appearance.contains("val corners = glass || Prefs.corners(ctx)"))
        assertTrue(appearance.contains("GlassSettingsPolicy.lightGlassTopAlpha(opacity, glassBlurActive)"))
        assertTrue(appearance.contains("GlassSettingsPolicy.lightGlassBottomAlpha(opacity, glassBlurActive)"))
        assertTrue(appearance.contains("KeyboardPalette.LIGHT_GLASS_RIM_OUTER"))
        assertTrue(appearance.contains("KeyboardPalette.LIGHT_GLASS_RIM_MID"))
        assertTrue(appearance.contains("KeyboardPalette.LIGHT_GLASS_RIM_INNER"))
        // 模糊子窗口深浅色都用 19dp 顶部圆角裁剪，不再只有深色有圆角
        assertTrue(appearance.contains("cornerTopPx = PANEL_CORNER_DP * ctx.resources.displayMetrics.density"))
        assertTrue(!appearance.contains("if (darkTheme) PANEL_CORNER_DP"))
        // 柔边仍只画顶部
        assertTrue(appearance.contains("LayerDrawable(arrayOf(base, TopOnlyDrawable(rim, r)))"))
    }

    @Test fun lightKeysUseTranslucentGlassFillAndBorder() {
        assertTrue(keyboard.contains("private fun glassWhiteColor(): Int = KeyboardPalette.LIGHT_GLASS_KEY_FILL"))
        assertTrue(keyboard.contains("KeyboardPalette.LIGHT_GLASS_KEY_STROKE"))
        assertTrue(keyboard.contains("KeyboardPalette.LIGHT_GLASS_ACTION_DISABLED"))
        assertTrue(keyboard.contains("KeyboardPalette.LIGHT_GLASS_SUB_TEXT"))
        assertTrue("胶囊/工具栏圆钮不能再用不透明白", !bar.contains("KeyboardPalette.LIGHT_PREDICTION_CAPSULE"))
        assertTrue(bar.contains("KeyboardPalette.LIGHT_GLASS_TOOL_FILL"))
        assertTrue(bar.contains("KeyboardPalette.LIGHT_GLASS_DIVIDER"))
        assertTrue(bar.contains("KeyboardPalette.LIGHT_GLASS_EXPANDED_BG"))
    }

    @Test fun lightOpacityFallsBackToReadableWhenBlurUnavailable() {
        assertEquals(0, GlassSettingsPolicy.lightGlassTopAlpha(0, blurAvailable = true))
        assertEquals(127, GlassSettingsPolicy.lightGlassTopAlpha(50, blurAvailable = true))
        assertEquals(255, GlassSettingsPolicy.lightGlassTopAlpha(100, blurAvailable = true))
        assertEquals(0, GlassSettingsPolicy.lightGlassBottomAlpha(0, blurAvailable = true))
        assertEquals(140, GlassSettingsPolicy.lightGlassBottomAlpha(50, blurAvailable = true))
        assertEquals(255, GlassSettingsPolicy.lightGlassBottomAlpha(100, blurAvailable = true))
        // 模糊不可用：抬到可读浅底兜底
        assertEquals(GlassSettingsPolicy.MIN_LIGHT_FALLBACK_ALPHA, GlassSettingsPolicy.lightGlassTopAlpha(0, blurAvailable = false))
        assertEquals(GlassSettingsPolicy.MIN_LIGHT_FALLBACK_ALPHA, GlassSettingsPolicy.lightGlassBottomAlpha(50, blurAvailable = false))
        assertEquals(255, GlassSettingsPolicy.lightGlassTopAlpha(100, blurAvailable = false))
    }
}
