package com.milanime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * AGSL 着色器静态断言：不依赖 Android 运行时（无真机也可在 JVM 单测里跑）。
 * 只校验结构性要素：版本标注、runtime 入口、backdrop 采样器、uniform 声明、
 * 无分支语法、强度参数确实参与计算。不做无意义的逐字符串匹配。
 */
class LiquidGlassShaderTest {

    private val source = LiquidGlassShader.SOURCE

    /** 去掉 // 行注释后的代码本体，用于分支/禁用语法检查。 */
    private val codeBody: String = source
        .lines()
        .filter { !it.trimStart().startsWith("//") }
        .joinToString("\n")

    @Test
    fun declaresVersionRuntimeEntryAndContentSampler() {
        assertTrue("缺少版本标注", source.contains("#version"))
        assertTrue("缺少 backdrop 采样器声明", source.contains("uniform shader content"))
        assertTrue("缺少 runtime 入口函数", source.contains("half4 main(float2 xy)"))
        assertTrue("入口必须通过 content.eval 采样背景", source.contains("content.eval("))
    }

    @Test
    fun declaresAllRequiredUniforms() {
        val declared = Regex("uniform\\s+(shader|float2|float|half4)\\s+(\\w+)")
            .findAll(source)
            .map { it.groupValues[2] }
            .toSet()
        listOf(
            "content", "viewSize", "cornerRadius", "edgeBand", "refraction",
            "dispersion", "fresnel", "sheen", "lensMagnify", "touchPoint",
            "touchStrength", "tint",
        ).forEach { name ->
            assertTrue("缺少 uniform 声明：$name", declared.contains(name))
        }
    }

    @Test
    fun shaderIsBranchFree() {
        assertFalse("着色器不得使用 if 分支", Regex("\\bif\\b").containsMatchIn(codeBody))
        assertFalse("着色器不得使用 else", Regex("\\belse\\b").containsMatchIn(codeBody))
        assertFalse("着色器不得使用 for 循环", Regex("\\bfor\\b").containsMatchIn(codeBody))
        assertFalse("着色器不得使用 while 循环", Regex("\\bwhile\\b").containsMatchIn(codeBody))
        assertFalse("着色器不得使用三元 ?: 分支", codeBody.contains("?"))
    }

    @Test
    fun hasSingleMainEntry() {
        assertEquals(1, Regex("half4 main\\(").findAll(codeBody).count())
    }

    @Test
    fun strengthUniformsAreActuallyUsedInBody() {
        // 每个强度 uniform 至少出现两次：一次 uniform 声明，一次参与主函数计算
        listOf("refraction", "dispersion", "fresnel", "sheen", "lensMagnify").forEach { name ->
            val occurrences = Regex("\\b$name\\b").findAll(source).count()
            assertTrue("$name 未在着色器主体中参与计算", occurrences >= 2)
        }
        assertTrue("tint 必须参与最终颜色混合", Regex("mix\\([^,]+,\\s*tint\\.rgb").containsMatchIn(codeBody))
        assertTrue("边缘带宽度由 edgeBand uniform 驱动", Regex("edgeBand").findAll(source).count() >= 2)
    }

    @Test
    fun tintWeightIsLowEnoughToKeepBackdropVisible() {
        // v0.9.276：tint 是混色权重，若 alpha 过高（如旧值 0xFF）会把 backdrop 整块刷成实色
        val alpha = (LiquidGlassShader.TINT_COLOR ushr 24) and 0xFF
        assertTrue("tint 混合权重必须为低透明度，实际 alpha=$alpha", alpha in 1..0x30)
    }

    @Test
    fun avoidsLegacyGlslBuiltins() {
        assertFalse("AGSL 不使用 sampler2D", codeBody.contains("sampler2D"))
        assertFalse("AGSL 不使用 gl_FragColor", codeBody.contains("gl_FragColor"))
        assertFalse("AGSL 用 eval 采样，不使用 texture()", codeBody.contains("texture("))
    }
}
