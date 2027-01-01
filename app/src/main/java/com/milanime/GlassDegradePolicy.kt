package com.milanime

/**
 * 液态玻璃效果档位。
 * - [NORMAL]：完整 AGSL 液态透镜（折射 + 色散 + 菲涅尔 + 高光 sheen）。
 * - [REDUCED]：保留弱化折射与菲涅尔，关闭色散与高光，减轻 GPU 开销。
 * - [OFF]：绕过 RuntimeShader，只保留系统模糊 + 色调（v0.9.84 既有路径）。
 */
internal enum class GlassLevel { NORMAL, REDUCED, OFF }

/**
 * 某一玻璃档位对应的着色器参数。[shaderEnabled] 为 false 时调用方应直接绕过 RuntimeShader。
 */
internal data class GlassEffectParams(
    val shaderEnabled: Boolean,
    val refraction: Float,
    val dispersion: Float,
    val fresnel: Float,
    val sheen: Float,
    /** v0.9.277：凸透镜放大强度（采样点向中心收拢的比例），OFF 档为 0 */
    val lensMagnify: Float,
) {
    companion object {
        fun forLevel(level: GlassLevel): GlassEffectParams = when (level) {
            GlassLevel.NORMAL -> GlassEffectParams(
                shaderEnabled = true,
                refraction = 1.0f,
                dispersion = 1.0f,
                fresnel = 1.0f,
                sheen = 1.0f,
                lensMagnify = 0.035f,
            )
            GlassLevel.REDUCED -> GlassEffectParams(
                shaderEnabled = true,
                refraction = 0.45f,
                dispersion = 0.0f,
                fresnel = 0.6f,
                sheen = 0.4f,
                lensMagnify = 0.015f,
            )
            GlassLevel.OFF -> GlassEffectParams(
                shaderEnabled = false,
                refraction = 0.0f,
                dispersion = 0.0f,
                fresnel = 0.0f,
                sheen = 0.0f,
                lensMagnify = 0.0f,
            )
        }
    }
}

/**
 * 纯 Kotlin 降级策略：根据最近帧耗时滚动计数决定玻璃档位，带滞后（hysteresis），避免在阈值附近反复横跳。
 *
 * 规则（无 Android 依赖，可直接 JVM 单测）：
 * - 连续 [downgradeStreak] 帧超过 [slowBudgetMs] → 降一档；
 * - 连续 [recoverStreak] 帧不高于 [recoverBudgetMs]（比慢帧阈值更宽松的恢复线）→ 升一档；
 * - 样本不足 [minSamples] 时不降级；单帧偶发掉帧不触发；
 * - 中间区间（不快不慢）帧让两个 streak 计数各衰减一格，既不加速降级也不加速恢复；
 * - 恢复逐级回升：OFF → REDUCED → NORMAL，不会一步回到 NORMAL。
 */
internal class GlassDegradePolicy(
    private val slowBudgetMs: Double = 20.0,
    private val recoverBudgetMs: Double = 13.5,
    private val downgradeStreak: Int = 4,
    private val recoverStreak: Int = 12,
    private val minSamples: Int = 4,
) {
    var level: GlassLevel = GlassLevel.NORMAL
        private set

    private var slowCount = 0
    private var fastCount = 0
    private var sampleCount = 0

    /** 喂入一帧总耗时（ms），返回当前档位。非法/负值帧被忽略，不改变状态。 */
    fun recordFrame(frameMs: Double): GlassLevel {
        if (!frameMs.isFinite() || frameMs < 0.0) return level
        sampleCount++
        when {
            frameMs > slowBudgetMs -> {
                slowCount++
                fastCount = 0
                if (sampleCount >= minSamples && slowCount >= downgradeStreak) {
                    level = level.down()
                    slowCount = 0
                }
            }
            frameMs <= recoverBudgetMs -> {
                fastCount++
                slowCount = 0
                if (level != GlassLevel.NORMAL && fastCount >= recoverStreak) {
                    level = level.up()
                    fastCount = 0
                }
            }
            else -> {
                // 中间阈值带：计数衰减，防止长时间悬在边界抖动
                slowCount = (slowCount - 1).coerceAtLeast(0)
                fastCount = (fastCount - 1).coerceAtLeast(0)
            }
        }
        return level
    }

    /** 复位到 NORMAL（窗口隐藏 / 下次弹键盘时调用）。 */
    fun reset() {
        level = GlassLevel.NORMAL
        slowCount = 0
        fastCount = 0
        sampleCount = 0
    }

    private fun GlassLevel.down(): GlassLevel = when (this) {
        GlassLevel.NORMAL -> GlassLevel.REDUCED
        GlassLevel.REDUCED -> GlassLevel.OFF
        GlassLevel.OFF -> GlassLevel.OFF
    }

    private fun GlassLevel.up(): GlassLevel = when (this) {
        GlassLevel.NORMAL -> GlassLevel.NORMAL
        GlassLevel.REDUCED -> GlassLevel.NORMAL
        GlassLevel.OFF -> GlassLevel.REDUCED
    }
}
