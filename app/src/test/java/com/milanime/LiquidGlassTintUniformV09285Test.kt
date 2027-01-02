package com.milanime

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * v0.9.285 回归：AGSL 里 tint 声明为普通 half4，不是 layout(color) 颜色 uniform。
 * 误用 setColorUniform 会在 Android 13+ 抛 IllegalArgumentException，导致液态透镜
 * 静默降级成纯模糊；这里锁死调用方式，防止再次写回 setColorUniform。
 */
class LiquidGlassTintUniformV09285Test {
    private fun source(path: String): String =
        listOf(File("src/main/java/com/milanime/$path"), File("app/src/main/java/com/milanime/$path"))
            .first { it.isFile }.readText()

    @Test
    fun tintIsSetAsFloatUniformAndNeverAsColorUniform() {
        val rawEffect = source("LiquidGlassEffect.kt")
        val effect = rawEffect.lines()
            .filterNot { it.trimStart().startsWith("//") || it.trimStart().startsWith("*") || it.trimStart().startsWith("/*") }
            .joinToString("\n")
        assertFalse("tint 不能用 setColorUniform", Regex("setColorUniform\\s*\\(\\s*LiquidGlassShader\\.UNIFORM_TINT").containsMatchIn(effect))
        assertFalse("LiquidGlassEffect 不再调用 setColorUniform", effect.contains("setColorUniform"))
        assertTrue("必须通过 applyTint 写 4 个浮点分量", effect.contains("setFloatUniform("))
        val shader = source("LiquidGlassShader.kt")
        assertTrue("tint 仍为普通 half4 uniform", shader.contains("uniform half4 tint;"))
        assertFalse("不得把 tint 改成 layout(color)", Regex("layout\\s*\\(\\s*color\\s*\\)\\s*uniform").containsMatchIn(shader))
    }
}
