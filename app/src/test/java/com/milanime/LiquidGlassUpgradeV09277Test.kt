package com.milanime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * v0.9.277 液态玻璃升级（官方 API 优先：Android 17 QPR2 原生 Backdrop + AGSL）：
 * 透镜前级轻模糊与面板模糊解耦、真透镜位移/放大、自适应 tint、交互式触点高光。
 */
class LiquidGlassUpgradeV09277Test {
    private val shader = File("src/main/java/com/milanime/LiquidGlassShader.kt").readText()
    private val effect = File("src/main/java/com/milanime/LiquidGlassEffect.kt").readText()
    private val backdrop = File("src/main/java/com/milanime/NativeBackdrop.kt").readText()
    private val keyboard = File("src/main/java/com/milanime/KeyboardView.kt").readText()
    private val bar = File("src/main/java/com/milanime/CandidateBar.kt").readText()
    private val glow = File("src/main/java/com/milanime/GlassTouchGlow.kt").readText()

    @Test fun lensBlurIsDecoupledFromHeavyPanelBlur() {
        // density 3：12dp 上限 36px，用户拉满 150px 时透镜仍只做轻模糊
        assertEquals(36f, GlassSettingsPolicy.lensBlurPx(150f, 3f), 0.001f)
        assertEquals(20f, GlassSettingsPolicy.lensBlurPx(20f, 3f), 0.001f)
        assertEquals(0f, GlassSettingsPolicy.lensBlurPx(0f, 3f), 0.001f)
        assertEquals(12f, GlassSettingsPolicy.LENS_MAX_BLUR_DP, 0.001f)
        assertTrue(backdrop.contains("GlassSettingsPolicy.lensBlurPx(radiusPx, dm.density)"))
        assertTrue("构建链使用轻模糊半径", backdrop.contains("buildChainHandle(\n                lensRadiusPx"))
        assertTrue("登记降级重放用同一轻模糊半径", backdrop.contains("ApplySpec(lensRadiusPx, saturation)"))
    }

    @Test fun lensBandScalesWithShortSideAndDpFloor() {
        // 宽 1200 高 800 density 3：6% 短边 = 48px > 10dp*3 = 30px
        assertEquals(48f, GlassSettingsPolicy.lensBandPx(1200f, 800f, 3f, 10f), 0.001f)
        // 小视图：dp 下限兜底
        assertEquals(30f, GlassSettingsPolicy.lensBandPx(300f, 200f, 3f, 10f), 0.001f)
        assertTrue(backdrop.contains("GlassSettingsPolicy.lensBandPx("))
        assertTrue(backdrop.contains("EDGE_BAND_DP"))
    }

    @Test fun shaderHasTrueLensProfileAndMagnification() {
        assertTrue(shader.contains("uniform float bandProfile") || shader.contains("float bandProfile = band * band;"))
        assertTrue("折射向内部二次衰减", shader.contains("refraction * bandProfile"))
        assertTrue("凸透镜放大 uniform", shader.contains("uniform float lensMagnify;"))
        assertTrue("采样点向中心收拢", shader.contains("float zoom = 1.0 - lensMagnify * refraction"))
        assertTrue("放大与折射合并成 src", shader.contains("float2 src = halfSize + p * zoom + refr;"))
        assertTrue("色散围绕原始 xy 位移", shader.contains("content.eval(xy + delta * (1.0 + disp))"))
        listOf("lensMagnify = 0.035f", "lensMagnify = 0.015f", "lensMagnify = 0.0f").forEach {
            assertTrue("档位参数应包含 $it", File("src/main/java/com/milanime/GlassDegradePolicy.kt").readText().contains(it))
        }
        assertTrue(effect.contains("LiquidGlassShader.UNIFORM_LENS_MAGNIFY, params.lensMagnify"))
        assertTrue(effect.contains("LiquidGlassShader.UNIFORM_LENS_MAGNIFY, 0.035f"))
    }

    @Test fun tintAdaptsToBackdropLuminanceWithoutExtraSampling() {
        assertTrue(shader.contains("half lum = dot(base, half3(0.299, 0.587, 0.114));"))
        assertTrue(shader.contains("float adapt = smoothstep(0.30, 0.85, float(lum));"))
        assertTrue(shader.contains("float tintA = clamp(tint.a * mix(0.65, 1.45, adapt), 0.0, 1.0);"))
        assertTrue("最终混色改用自适应权重", shader.contains("color = mix(color, tint.rgb, tintA);"))
    }

    @Test fun interactiveTouchGlowFollowsFingerWithoutShaderRebuild() {
        assertEquals(46, GlassTouchGlowPolicy.DARK_ALPHA)
        assertEquals(34, GlassTouchGlowPolicy.LIGHT_ALPHA)
        assertEquals(64f, GlassTouchGlowPolicy.RADIUS_DP, 0.001f)
        assertTrue("光斑只创建一次 RadialGradient", glow.contains("private var shader: RadialGradient? = null"))
        assertTrue("跟随触点只更新 Matrix", glow.contains("s.setLocalMatrix(matrix)"))
        assertTrue("键帽按下叠交互高光", keyboard.contains("touchGlow.draw("))
        assertTrue("键帽高光裁剪在键帽圆角内", keyboard.contains("pressedClipPath.addRoundRect(r, radius, radius, Path.Direction.CW)"))
        assertTrue("触点坐标热路径更新", keyboard.contains("ptrX[slot] = x") && keyboard.contains("ptrY[slot] = y"))
        assertTrue("候选格按下叠交互高光", bar.contains("if (pressed && glassMode && glowActive)"))
        assertTrue("候选格只刷新按下槽位", bar.contains("invalidateSlot(pressedKind, pressedIndex)"))
    }
}
