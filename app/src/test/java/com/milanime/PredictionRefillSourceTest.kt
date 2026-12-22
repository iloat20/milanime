package com.milanime

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class PredictionRefillSourceTest {
    private val ime = File("src/main/java/com/milanime/ImeService.kt").readText()

    @Test fun applySnapshotSchedulesRefillBeforeLocalEmptyEarlyReturn() {
        val block = ime.substringAfter("val localPreds =").substringBefore("// 组字态")
        assertTrue(block.contains("PredictionHygienePolicy.shouldScheduleRefill("))
        assertTrue("应先安排回填", block.indexOf("schedulePredictionRefill()") < block.indexOf("localPreds.isEmpty()"))
        assertTrue(block.contains("predictionRefill3") || ime.contains("predictionRefill3"))
        assertTrue(ime.contains("mainHandler.postDelayed(r3, 240L)"))
        val cancel = ime.substringAfter("private fun cancelPredictionRefill()").substringBefore("private fun schedulePredictionRefill()")
        assertTrue("取消回填必须移除第三个轮询", cancel.contains("predictionRefill3"))
        val schedule = ime.substringAfter("private fun schedulePredictionRefill()").substringBefore("private fun promoteRemembered")
        assertTrue("第三次轮询仍校验会话 token", schedule.substringAfter("val r3 = Runnable").contains("token == inputSessionToken"))
    }
}