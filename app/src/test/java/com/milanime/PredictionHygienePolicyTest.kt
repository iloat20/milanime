package com.milanime

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PredictionHygienePolicyTest {
    @Test fun oneOffSingleCharPairIsHidden() {
        assertFalse(PredictionHygienePolicy.displayable("会议", "痪", 1))
        assertTrue(PredictionHygienePolicy.displayable("会议", "痪", 2))
        assertTrue(PredictionHygienePolicy.displayable("会议", "纪要", 1))
        assertFalse(PredictionHygienePolicy.displayable("会议", "会议", 2))
        assertFalse(PredictionHygienePolicy.displayable("会议", "abc", 5))
    }

    @Test fun refillIsScheduledWhenLocalWordsExistAndEngineIsNotReady() {
        assertTrue(PredictionHygienePolicy.shouldScheduleRefill(false, true, false))
        assertFalse("组字态不回填", PredictionHygienePolicy.shouldScheduleRefill(true, true, false))
        assertFalse("预测关闭不回填", PredictionHygienePolicy.shouldScheduleRefill(false, false, false))
        assertFalse("引擎已就绪无需轮询", PredictionHygienePolicy.shouldScheduleRefill(false, true, true))
    }
}