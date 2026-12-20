package com.milanime

import org.junit.Assert.assertEquals
import org.junit.Test

class GlassDegradePolicyTest {

    @Test
    fun startsAtNormal() {
        val p = GlassDegradePolicy()
        assertEquals(GlassLevel.NORMAL, p.level)
    }

    @Test
    fun singleSlowFrameDoesNotDowngrade() {
        val p = GlassDegradePolicy()
        p.recordFrame(25.0)
        assertEquals(GlassLevel.NORMAL, p.level)
    }

    @Test
    fun sustainedSlowFramesDowngradeThroughLevels() {
        val p = GlassDegradePolicy()
        repeat(4) { p.recordFrame(25.0) }
        assertEquals(GlassLevel.REDUCED, p.level)
        repeat(4) { p.recordFrame(25.0) }
        assertEquals(GlassLevel.OFF, p.level)
    }

    @Test
    fun offStaysOffWhenStillSlow() {
        val p = GlassDegradePolicy()
        repeat(8) { p.recordFrame(25.0) }
        assertEquals(GlassLevel.OFF, p.level)
        repeat(4) { p.recordFrame(25.0) }
        assertEquals(GlassLevel.OFF, p.level)
    }

    @Test
    fun recoveryIsHystereticAndTwoStage() {
        val p = GlassDegradePolicy()
        repeat(8) { p.recordFrame(25.0) }
        assertEquals(GlassLevel.OFF, p.level)
        // recoverStreak = 12 帧快帧：OFF → REDUCED
        repeat(12) { p.recordFrame(10.0) }
        assertEquals(GlassLevel.REDUCED, p.level)
        // 再 12 帧快帧：REDUCED → NORMAL
        repeat(12) { p.recordFrame(10.0) }
        assertEquals(GlassLevel.NORMAL, p.level)
    }

    @Test
    fun middleBandFramesDoNotTriggerRecovery() {
        val p = GlassDegradePolicy()
        repeat(8) { p.recordFrame(25.0) }
        assertEquals(GlassLevel.OFF, p.level)
        // 处于 recoverBudgetMs 与 slowBudgetMs 之间的中间阈值带：不满足快帧恢复线
        repeat(30) { p.recordFrame(16.0) }
        assertEquals(GlassLevel.OFF, p.level)
    }

    @Test
    fun invalidFramesAreIgnored() {
        val p = GlassDegradePolicy()
        p.recordFrame(Double.NaN)
        p.recordFrame(-5.0)
        assertEquals(GlassLevel.NORMAL, p.level)
    }

    @Test
    fun resetReturnsToNormal() {
        val p = GlassDegradePolicy()
        repeat(8) { p.recordFrame(25.0) }
        p.reset()
        assertEquals(GlassLevel.NORMAL, p.level)
    }

    @Test
    fun normalLevelDoesNotUpgradeFurther() {
        val p = GlassDegradePolicy()
        repeat(20) { p.recordFrame(10.0) }
        assertEquals(GlassLevel.NORMAL, p.level)
    }

    @Test
    fun effectParamsTrackLevel() {
        val normal = GlassEffectParams.forLevel(GlassLevel.NORMAL)
        val reduced = GlassEffectParams.forLevel(GlassLevel.REDUCED)
        val off = GlassEffectParams.forLevel(GlassLevel.OFF)
        assertEquals(true, normal.shaderEnabled)
        assertEquals(1.0f, normal.refraction, 0.001f)
        assertEquals(false, off.shaderEnabled)
        assertEquals(0.0f, off.refraction, 0.001f)
        assertEquals(true, reduced.shaderEnabled)
        assertEquals(0.0f, reduced.dispersion, 0.001f)
    }
}
