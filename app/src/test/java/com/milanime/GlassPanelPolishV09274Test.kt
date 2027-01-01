package com.milanime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** v0.9.274 玻璃面板升级：键帽顶部镜面高光 + 低帧时收窄系统背景模糊半径 + 去无谓重烘焙。 */
class GlassPanelPolishV09274Test {
    private val keyboard = File("src/main/java/com/milanime/KeyboardView.kt").readText()
    private val blurWindow = File("src/main/java/com/milanime/GlassBlurWindow.kt").readText()
    private val appearance = File("src/main/java/com/milanime/ImeAppearanceController.kt").readText()
    private val bridge = File("src/main/java/com/milanime/GlassPerfBridge.kt").readText()

    @Test fun degradedBlurRadiusScalesByGlassLevel() {
        // NORMAL 保持用户设置半径；REDUCED 60%；OFF 35%；下限 12px；0 仍为 0
        assertEquals(80, GlassSettingsPolicy.degradedBlurRadiusPx(80, GlassLevel.NORMAL))
        assertEquals(48, GlassSettingsPolicy.degradedBlurRadiusPx(80, GlassLevel.REDUCED))
        assertEquals(28, GlassSettingsPolicy.degradedBlurRadiusPx(80, GlassLevel.OFF))
        assertEquals(12, GlassSettingsPolicy.degradedBlurRadiusPx(20, GlassLevel.OFF))
        assertEquals(8, GlassSettingsPolicy.degradedBlurRadiusPx(8, GlassLevel.OFF))
        assertEquals(0, GlassSettingsPolicy.degradedBlurRadiusPx(0, GlassLevel.OFF))
        assertEquals(150, GlassSettingsPolicy.degradedBlurRadiusPx(300, GlassLevel.NORMAL))
        assertEquals(90, GlassSettingsPolicy.degradedBlurRadiusPx(300, GlassLevel.REDUCED))
    }

    @Test fun blurWindowAppliesDegradedRadiusAndReactsToLevelChanges() {
        assertTrue(blurWindow.contains("GlassSettingsPolicy.degradedBlurRadiusPx(radiusPx, degradeLevel)"))
        assertTrue(blurWindow.contains("window.setBackgroundBlurRadius(effective)"))
        assertTrue("档位变化时刷新子窗口模糊半径", blurWindow.contains("if (visible) refresh()"))
        assertTrue("外观控制器监听降级档位", appearance.contains("GlassPerfBridge.addOnLevelChanged(glassLevelListener)"))
        assertTrue("销毁时注销降级监听", appearance.contains("GlassPerfBridge.removeOnLevelChanged(glassLevelListener)"))
        assertTrue(bridge.contains("fun removeOnLevelChanged(listener: Runnable)"))
    }

    @Test fun glassKeysGetTopSheenWithoutRebakingOnOpacity() {
        assertEquals(0x0AFFFFFF, KeyboardPalette.DARK_GLASS_KEY_SHEEN_TOP)
        assertEquals(0x29FFFFFF, KeyboardPalette.LIGHT_GLASS_KEY_SHEEN_TOP)
        assertTrue(keyboard.contains("private fun drawGlassKeySheen(canvas: Canvas, rect: RectF, radius: Float)"))
        assertTrue("普通键静态烘焙叠顶光", keyboard.contains("drawGlassKeySheen(canvas, r, radius)"))
        assertTrue("启用态 Shift/动作键动态绘制叠顶光", keyboard.contains("if (!sheenDisabled) drawGlassKeySheen(canvas, rect, radius)"))
        assertTrue("投影模糊滤镜复用单例（深色 2.2dp / 浅色 1.6dp 两档）",
            keyboard.contains("glassShadowFilterLight") && keyboard.contains("setMaskFilter(if (lightGlass) glassShadowFilterLight else glassShadowFilter)"))
        assertTrue("玻璃层签名不再包含 glassOpacity", !keyboard.contains("glassSigOpacity"))
    }
}
