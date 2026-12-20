package com.milaniem

import org.junit.Assert.assertEquals
import org.junit.Test

class KeyTextGeometryTest {
    @Test fun allKeyLabelsDrawOnKeyCapVisualCenter() {
        val density = 3f
        val cap = KeyTextGeometry.capRect(24f, 10f, 90f, 54f)
        for ((name, label) in listOf("letter" to "a", "hint" to "1", "digit" to "7", "symbol" to "符号", "action" to "完成")) {
            assertEquals("$name 主字/文字中心必须等于键帽视觉中心", cap.centerX, KeyTextGeometry.labelCenterX(cap.left, cap.right, label), 0.5f * density)
        }
        // 主字与副字 hint 共用同一水平中心（不因字号/advance 差异偏移）
        assertEquals(KeyTextGeometry.labelCenterX(cap.left, cap.right, "a"),
            KeyTextGeometry.hintCenterX(cap.left, cap.right, "1"), 0.01f)
        // 示例：键帽视觉中心 (57dp) 与左右内缩无关，偏差 ≤0.5dp
        assertEquals(57f, KeyTextGeometry.labelCenterX(24f, 90f, "符号"), 0.5f)
    }
}
