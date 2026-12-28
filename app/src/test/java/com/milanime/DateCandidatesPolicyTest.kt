package com.milanime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Calendar
import java.util.TimeZone

class DateCandidatesPolicyTest {
    @Test fun formatsLocalDateWeekdayAndTime() {
        val tz = TimeZone.getTimeZone("Asia/Shanghai")
        val cal = Calendar.getInstance(tz).apply {
            set(2026, Calendar.DECEMBER, 28, 9, 5, 0)
            set(Calendar.MILLISECOND, 0)
        }
        val out = DateCandidatesPolicy.generate(cal.timeInMillis, tz)
        assertEquals("2026-12-28", out.first { it.label == "今天" }.text)
        assertEquals("2026年12月28日", out.first { it.label == "中文日期" }.text)
        assertEquals("09:05", out.first { it.label == "现在时间" }.text)
        assertEquals("星期一", out.first { it.label == "星期" }.text)
        assertEquals("2026年12月28日 星期一", out.first { it.label == "完整日期" }.text)
        assertEquals("2026-12-28 09:05", out.first { it.label == "日期时间" }.text)
        assertTrue(out.all { it.label.isNotBlank() && it.text.isNotBlank() })
    }
}
