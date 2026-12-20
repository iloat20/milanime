package com.milanime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/** v0.9.96（P2-2）：相同 preedit/触点偏移复用 variants 结果，不重复构造；不同触点仍独立缓存。 */
class PinyinCorrectionCacheV0996Test {
    @Test fun samePreeditAndTouchReusesCachedListWithoutChangingResult() {
        val pre = "nihkao"
        val dx = floatArrayOf(0.2f, Float.NaN, 0.4f, Float.NaN, Float.NaN, Float.NaN)
        val dy = floatArrayOf(-0.1f, Float.NaN, 0.3f, Float.NaN, Float.NaN, Float.NaN)
        val a = PinyinCorrection.variants(pre, dx, dy)
        val b = PinyinCorrection.variants(pre, dx.copyOf(), dy.copyOf())
        assertSame("相同 preedit+触点应命中同一缓存对象", a, b)
        assertEquals(a.size, b.size)
        assertTrue(a.contains("nihao"))
        // 正常合法输入仍为空且被缓存
        val ok1 = PinyinCorrection.variants("nihao")
        val ok2 = PinyinCorrection.variants("nihao")
        assertTrue(ok1.isEmpty())
        assertSame(ok1, ok2)
        // 不同触点坐标不得复用错误条目
        val different = PinyinCorrection.variants(pre, floatArrayOf(-0.9f, 0.8f, -0.7f, 0.6f, -0.5f, 0.4f), dy)
        assertTrue(different.isNotEmpty())
        assertEquals(a.first(), PinyinCorrection.variants(pre, dx, dy).first())
        // 触点长度/是否存在变化（同一 preedit）必须命中不同 key，不能复用旧结果
        val noTouch = PinyinCorrection.variants(pre)
        val withTouch = PinyinCorrection.variants(pre, dx, dy)
        assertTrue(noTouch !== withTouch)
        val changedDx = dx.copyOf().also { it[0] = -0.8f }
        assertTrue(PinyinCorrection.variants(pre, changedDx, dy) !== withTouch)
    }

    @Test fun cacheBoundedAndDeterministicAcrossManyKeys() {
        val first = PinyinCorrection.variants("nihkao")
        val expected = first.toList()
        repeat(80) { i ->
            val s = "nih" + ('a' + (i % 26)) + "a" + ('a' + ((i / 26) % 26))
            PinyinCorrection.variants(s)
        }
        // LRU 有界但结果仍确定，不因淘汰产生差异
        assertEquals(expected, PinyinCorrection.variants("nihkao"))
        // 首选顺序稳定：重复调用 20 次完全一致
        val base = PinyinCorrection.variants("zhonggou")
        repeat(20) { assertEquals(base, PinyinCorrection.variants("zhonggou")) }
    }
}
