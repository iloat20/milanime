package com.milanime

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** v0.9.276 液态玻璃升级：tint 权重修正、圆角/边缘带按 dp 传入、展开态按最终尺寸重建 Backdrop。 */
class LiquidGlassUpgradeV09276Test {
    private val shader = File("src/main/java/com/milanime/LiquidGlassShader.kt").readText()
    private val effect = File("src/main/java/com/milanime/LiquidGlassEffect.kt").readText()
    private val backdrop = File("src/main/java/com/milanime/NativeBackdrop.kt").readText()
    private val bar = File("src/main/java/com/milanime/CandidateBar.kt").readText()

    @Test fun shaderAddsDensityScaledEdgeBandAndSpecularLip() {
        assertTrue(shader.contains("uniform float edgeBand;"))
        assertTrue("折射带宽度改为按 edgeBand 缩放", shader.contains("float refrPx = bandWidth * 0.30 * refraction * bandProfile;"))
        assertTrue("边缘内侧细高光唇线", shader.contains("float lip = (1.0 - smoothstep(0.0, 2.5, abs(d + 2.0))) * fresnel;"))
        assertTrue("tint 为低alpha淡染色", (LiquidGlassShader.TINT_COLOR ushr 24) in 1..0x30)
    }

    @Test fun buildChainAcceptsCornerAndBandPx() {
        assertTrue(effect.contains("cornerRadiusPx: Float = 0f"))
        assertTrue(effect.contains("edgeBandPx: Float = 0f"))
        assertTrue(effect.contains("LiquidGlassShader.UNIFORM_EDGE_BAND"))
        assertTrue("预热也设置 edgeBand", effect.contains("LiquidGlassShader.UNIFORM_EDGE_BAND, 24f"))
        assertTrue(backdrop.contains("PANEL_CORNER_DP = 19f"))
        assertTrue(backdrop.contains("EDGE_BAND_DP = 10f"))
        assertTrue(backdrop.contains("cornerRadiusPx = cornerPx"))
        assertTrue(backdrop.contains("edgeBandPx = bandPx"))
    }

    @Test fun expandedBackdropRebuildsAfterFinalLayout() {
        assertTrue(bar.contains("override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int)"))
        assertTrue(bar.contains("if ((w != oldw || h != oldh) && w > 0 && h > 0 && glassMode && expanded) {"))
        assertTrue(bar.contains("updateNativeBackdrop()"))
    }
}
