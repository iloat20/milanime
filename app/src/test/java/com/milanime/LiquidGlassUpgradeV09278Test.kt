package com.milanime

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * v0.9.278 液态玻璃交互升级（官方 RuntimeShader uniform 实时驱动）：
 * 展开候选栏的交互式高光从「单格 Canvas 裁剪光斑」升级为「整块玻璃表面 AGSL 连续受光」，
 * 触点移动只更新 shader uniform（不重建 RenderEffect），Canvas 格子高光降级为兜底。
 */
class LiquidGlassUpgradeV09278Test {
    private val shader = File("src/main/java/com/milanime/LiquidGlassShader.kt").readText()
    private val effect = File("src/main/java/com/milanime/LiquidGlassEffect.kt").readText()
    private val backdrop = File("src/main/java/com/milanime/NativeBackdrop.kt").readText()
    private val bar = File("src/main/java/com/milanime/CandidateBar.kt").readText()

    @Test fun shaderHasContinuousTouchSpecular() {
        assertTrue(shader.contains("uniform float2 touchPoint;"))
        assertTrue(shader.contains("uniform float touchStrength;"))
        assertTrue(shader.contains("float touchDist = length(uv - touchPoint);"))
        assertTrue(shader.contains("(1.0 - smoothstep(0.0, 0.42, touchDist)) * touchStrength"))
        assertTrue(shader.contains("touchSpot = touchSpot * touchSpot;"))
        assertTrue("触点高光并入最终 highlight", shader.contains("sheenLine * 0.5 + touchSpot * 0.35"))
    }

    @Test fun chainHandleUpdatesUniformWithoutRebuildingEffect() {
        assertTrue(effect.contains("class ChainHandle internal constructor("))
        assertTrue(effect.contains("fun setTouch(u: Float, v: Float, strength: Float)"))
        assertTrue(effect.contains("LiquidGlassShader.UNIFORM_TOUCH_POINT, u, v"))
        assertTrue(effect.contains("LiquidGlassShader.UNIFORM_TOUCH_STRENGTH"))
        assertTrue(effect.contains("fun buildChainHandle("))
        assertTrue("旧 buildChain 委托句柄版本保持签名", effect.contains("?.effect"))
        assertTrue("预热设置默认触点与强度 0", effect.contains("LiquidGlassShader.UNIFORM_TOUCH_STRENGTH, 0f"))
    }

    @Test fun nativeBackdropExposesTouchUpdateForActiveView() {
        assertTrue(backdrop.contains("private val handles = WeakHashMap<View, LiquidGlassEffect.ChainHandle>()"))
        assertTrue(backdrop.contains("LiquidGlassEffect.buildChainHandle("))
        assertTrue(backdrop.contains("fun setTouch(view: View, x: Float, y: Float, strength: Float): Boolean"))
        assertTrue("坐标归一化到 0..1", backdrop.contains("(x / w).coerceIn(0f, 1f)"))
        assertTrue("清除时移除句柄", backdrop.contains("handles.remove(view)"))
    }

    @Test fun candidateBarThrottlesTouchUpdatesAndKeepsCanvasFallback() {
        assertTrue(bar.contains("private fun updateShaderTouch(x: Float, y: Float, strength: Float, force: Boolean = false)"))
        assertTrue(bar.contains("private const val SHADER_TOUCH_STEP_DP = 8f"))
        assertTrue(bar.contains("NativeBackdrop.setTouch(this, x, y, strength)"))
        assertTrue("按下立即点亮", bar.contains("updateShaderTouch(event.x, event.y, 1f, force = true)"))
        assertTrue("抬手清光斑", bar.contains("updateShaderTouch(glowX, glowY, 0f, force = true)"))
        assertTrue("兜底：未挂 shader 链时仍画格子 Canvas 高光", bar.contains("if (!backdropApplied) {"))
    }
}
