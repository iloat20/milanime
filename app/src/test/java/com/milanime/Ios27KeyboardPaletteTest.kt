package com.milanime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** iOS 27 系统键盘实测色号落地：深/浅色面板、键帽、候选文字、分隔线、胶囊与系统蓝。 */
class Ios27KeyboardPaletteTest {
    @Test fun measuredDarkAndLightColorsMatchSpec() {
        // v0.9.281 深色模式按用户参考截图实测校准：底板 #161616 / 字母与空格键 #393939 /
        // 功能键 #242424 / 主文字 #ECECEC / 键顶符号 #868686 / 禁用动作文字 #5C5C5C
        assertEquals(0xFF161616.toInt(), KeyboardPalette.DARK_PLATTER)
        assertEquals(0xFF393939.toInt(), KeyboardPalette.DARK_KEY_FILL)
        assertEquals(0xFF242424.toInt(), KeyboardPalette.DARK_KEY_FUNCTION)
        assertEquals(0xFF444444.toInt(), KeyboardPalette.DARK_KEY_PRESSED)
        assertEquals(0xFFECECEC.toInt(), KeyboardPalette.DARK_CANDIDATE_TEXT)
        assertEquals(0xFF333333.toInt(), KeyboardPalette.DARK_DIVIDER)
        assertEquals(0xFF242424.toInt(), KeyboardPalette.DARK_PREDICTION_CAPSULE)
        assertEquals(0xFF242424.toInt(), KeyboardPalette.DARK_ACTION_DISABLED)
        assertEquals(0xFF5C5C5C.toInt(), KeyboardPalette.DARK_ACTION_DISABLED_TEXT)
        assertEquals(0xFF5789DA.toInt(), KeyboardPalette.DARK_ACTION_BLUE)

        // v0.9.157 白天键盘按用户参考图实测校准：中性白底、近白键帽、近黑主文字
        assertEquals(0xFFF8F8F8.toInt(), KeyboardPalette.LIGHT_PLATTER)
        assertEquals(0xFFFDFDFD.toInt(), KeyboardPalette.LIGHT_KEY_FILL)
        assertEquals(0xFFE9E9E9.toInt(), KeyboardPalette.LIGHT_KEY_PRESSED)
        assertEquals(0xFF151515.toInt(), KeyboardPalette.LIGHT_CANDIDATE_TEXT)
        assertEquals(0xFFE3E3E3.toInt(), KeyboardPalette.LIGHT_DIVIDER)
        assertEquals(0xFFFDFDFD.toInt(), KeyboardPalette.LIGHT_PREDICTION_CAPSULE)

        assertEquals(0xFF007AFF.toInt(), KeyboardPalette.SYSTEM_ACTION_BLUE)
        assertTrue(File("src/main/java/com/milanime/KeyboardView.kt").readText().contains("KeyboardPalette.DARK_KEY_FUNCTION"))
    }

    @Test fun pressedKeyKeepsBaseFillWithoutGrayPressTint() {
        val keyboard = File("src/main/java/com/milanime/KeyboardView.kt").readText()
        assertTrue("按键按下不得叠灰色按下态 overlay", !keyboard.contains("LIGHT_KEY_PRESSED"))
        assertTrue("按键按下不得切到灰色键帽", !keyboard.contains("DARK_KEY_PRESSED"))
        assertTrue("按下不得叠半透明灰黑罩层", !keyboard.contains("0x24000000"))
        assertTrue("按下不得叠白色 pressPaint", !keyboard.contains("pressPaint"))
        assertTrue("按下不得叠激活态按压提亮", !keyboard.contains("ACTIVE_PRESS_OVERLAY"))
        assertTrue("按下不得重画键帽叠暗", !keyboard.contains("drawKey(canvas, pk)"))
    }

    @Test fun panelAndKeyboardSurfacesUseMeasuredPalette() {
        assertEquals(KeyboardPalette.DARK_GLASS_PANEL_RGB and 0xFFFFFF, GlassSettingsPolicy.DARK_BASE_RGB)
        assertEquals(KeyboardPalette.LIGHT_PLATTER and 0xFFFFFF, GlassSettingsPolicy.LIGHT_BASE_RGB)
        // v0.9.281 深色键帽改参考截图实色：面板基色 #161616 / 字母键与圆钮 #393939 / 功能键 #242424
        assertEquals(0x161616, KeyboardPalette.DARK_GLASS_PANEL_RGB)
        assertEquals(0xFF393939.toInt(), KeyboardPalette.DARK_GLASS_KEY_FILL)
        assertEquals(0xFF393939.toInt(), KeyboardPalette.DARK_GLASS_TOOL_FILL)
        assertEquals(0xFF242424.toInt(), KeyboardPalette.DARK_GLASS_KEY_FUNCTION)
        assertEquals(0xFF414141.toInt(), KeyboardPalette.DARK_GLASS_KEY_STROKE)
        assertEquals(0xFF868686.toInt(), KeyboardPalette.DARK_GLASS_SUB_TEXT)
        val keyboard = File("src/main/java/com/milanime/KeyboardView.kt").readText()
        val bar = File("src/main/java/com/milanime/CandidateBar.kt").readText()
        val appearance = File("src/main/java/com/milanime/ImeAppearanceController.kt").readText()
        assertTrue(keyboard.contains("KeyboardPalette.DARK_PLATTER"))
        assertTrue(keyboard.contains("KeyboardPalette.DARK_KEY_FILL"))
        assertTrue(keyboard.contains("KeyboardPalette.SYSTEM_ACTION_BLUE"))
        assertTrue(bar.contains("KeyboardPalette.DARK_CANDIDATE_TEXT"))
        assertTrue(bar.contains("KeyboardPalette.DARK_DIVIDER"))
        assertTrue(bar.contains("KeyboardPalette.LIGHT_CANDIDATE_TEXT"))
        assertTrue(bar.contains("KeyboardPalette.LIGHT_GLASS_DIVIDER"))
        assertEquals(0xFFE3E3E3.toInt(), KeyboardPalette.LIGHT_DIVIDER)
        assertTrue(appearance.contains("KeyboardPalette.LIGHT_PLATTER_RGB"))
        // v0.9.273 白天透明磨砂：键帽改半透明白（LIGHT_GLASS_KEY_FILL），与深色同一套玻璃结构
        assertTrue("白天键帽应为半透明玻璃白", keyboard.contains("private fun glassWhiteColor(): Int = KeyboardPalette.LIGHT_GLASS_KEY_FILL"))
    }
}
