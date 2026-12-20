package com.milanime

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DrawCullingPolicyTest {
    @Test fun validClipRequiresPositiveArea() {
        assertTrue(DrawCullingPolicy.isValidClip(0, 0, 10, 10))
        assertFalse(DrawCullingPolicy.isValidClip(10, 0, 10, 10))
        assertFalse(DrawCullingPolicy.isValidClip(0, 10, 10, 10))
        assertFalse(DrawCullingPolicy.isValidClip(12, 0, 10, 10))
    }

    @Test fun skipsKeysOutsideDirtyClip() {
        // dirty clip = 单个键区域 [100,200]×[500,700]
        assertTrue(DrawCullingPolicy.intersects(90f, 510f, 220f, 690f, 100, 500, 200, 700))
        assertFalse("左侧完全在外", DrawCullingPolicy.intersects(0f, 500f, 100f, 700f, 100, 500, 200, 700))
        assertFalse("上方完全在外", DrawCullingPolicy.intersects(90f, 400f, 220f, 500f, 100, 500, 200, 700))
        assertFalse("右侧完全在外", DrawCullingPolicy.intersects(200f, 500f, 300f, 700f, 100, 500, 200, 700))
        assertFalse("下方完全在外", DrawCullingPolicy.intersects(90f, 700f, 220f, 800f, 100, 500, 200, 700))
        assertFalse("空矩形不绘制", DrawCullingPolicy.intersects(150f, 550f, 150f, 650f, 100, 500, 200, 700))
    }
}
