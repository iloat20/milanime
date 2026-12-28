package com.milanime

import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Locale
import java.util.TimeZone

/**
 * 本地日期/时间/星期候选（v0.9.232，纯 Kotlin、无权限）：
 * 直接按设备本地时区生成固定格式，供工具栏本地工具面板点按上屏。
 * 不联网、不读取输入框、不落盘。
 */
object DateCandidatesPolicy {
    data class Candidate(val label: String, val text: String)

    /** 生成日期/时间快捷上屏项；每项 label 用于按钮显示，text 为实际上屏文字。 */
    fun generate(nowMs: Long, timeZone: TimeZone = TimeZone.getDefault()): List<Candidate> {
        val cal = Calendar.getInstance(timeZone, Locale.CHINA).apply { timeInMillis = nowMs }
        fun fmt(pattern: String): String =
            SimpleDateFormat(pattern, Locale.CHINA).apply { this.timeZone = timeZone }.format(cal.time)
        val isoDate = fmt("yyyy-MM-dd")
        val cnDate = fmt("yyyy年M月d日")
        val time = fmt("HH:mm")
        val weekday = when (cal.get(Calendar.DAY_OF_WEEK)) {
            Calendar.SUNDAY -> "星期日"
            Calendar.MONDAY -> "星期一"
            Calendar.TUESDAY -> "星期二"
            Calendar.WEDNESDAY -> "星期三"
            Calendar.THURSDAY -> "星期四"
            Calendar.FRIDAY -> "星期五"
            else -> "星期六"
        }
        return listOf(
            Candidate("今天", isoDate),
            Candidate("中文日期", cnDate),
            Candidate("现在时间", time),
            Candidate("星期", weekday),
            Candidate("完整日期", "$cnDate $weekday"),
            Candidate("日期时间", "$isoDate $time"),
        )
    }
}
