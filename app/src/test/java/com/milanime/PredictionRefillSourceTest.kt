package com.milanime

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class PredictionRefillSourceTest {
    private val pres = File("src/main/java/com/milanime/ImePresentationController.kt").readText()

    @Test fun applySnapshotSchedulesRefillBeforeLocalEmptyEarlyReturn() {
        val block = pres.substringAfter("val localPreds =").substringBefore("// v0.9.149")
        assertTrue(block.contains("PredictionHygienePolicy.shouldScheduleRefill("))
        assertTrue("应先安排回填", block.indexOf("schedulePredictionRefill()") < block.indexOf("localPreds.isEmpty()"))
        assertTrue(pres.contains("predictionRefill3"))
        assertTrue(pres.contains("host.mainPostTask(r3, 240L)"))
        val cancel = pres.substringAfter("fun cancelPredictionRefill()").substringBefore("private fun schedulePredictionRefill()")
        assertTrue("取消回填必须移除第三个轮询", cancel.contains("predictionRefill3"))
        val schedule = pres.substringAfter("private fun schedulePredictionRefill()").substringBefore("/** 解析 native 打包快照")
        assertTrue("第三次轮询仍校验会话 token", schedule.substringAfter("val r3 = Runnable").contains("token == host.inputSessionToken"))
    }
}
