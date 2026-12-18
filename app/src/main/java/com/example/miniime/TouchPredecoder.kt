package com.example.miniime

import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.sqrt

/**
 * 轻量触点预解码器（纯 Kotlin，离线）：根据按键落点相对键心的偏移，判断用户更可能
 * 想按哪个邻近键，为拼音纠错提供候选字母偏好。借鉴多指触摸 pre-decoder 思路：
 * 不直接改上屏字母，只在纠错变体生成时给落点方向的邻键更高优先级。
 */
object TouchPredecoder {
    /** 标准 QWERTY 三行字母键中心（键宽为 1 单位；第二行右移 0.5，第三行右移 1.0） */
    private val POS: Map<Char, Pair<Float, Float>> = buildMap {
        val rows = arrayOf(
            "qwertyuiop" to 0f,
            "asdfghjkl" to 0.5f,
            "zxcvbnm" to 1.0f,
        )
        for ((row, offset) in rows) {
            for (i in row.indices) put(row[i], (offset + i) to rows.indexOfFirst { it.first === row }.toFloat())
        }
    }
    private val posKeys = POS.keys.toCharArray()
    private val posX = FloatArray(posKeys.size) { POS[posKeys[it]]!!.first }
    private val posY = FloatArray(posKeys.size) { POS[posKeys[it]]!!.second }

    private fun indexOf(c: Char): Int {
        for (i in posKeys.indices) if (posKeys[i] == c) return i
        return -1
    }

    /** 几何相邻字母（距离约 1 个键宽内，包含上下行斜邻键） */
    fun neighborLetters(letter: Char): List<Char> {
        val i = indexOf(letter.lowercaseChar())
        if (i < 0) return emptyList()
        val out = ArrayList<Char>(6)
        for (j in posKeys.indices) {
            if (j == i) continue
            val dx = posX[j] - posX[i]
            val dy = posY[j] - posY[i]
            val d = hypot(dx, dy)
            if (d <= 1.22f) out.add(posKeys[j])
        }
        out.sortBy { c ->
            val j = indexOf(c)
            hypot(posX[j] - posX[i], posY[j] - posY[i])
        }
        return out
    }

    /**
     * 落点偏向的邻键（最多 2 个）：dx/dy 为相对键宽/键高的归一化偏移。
     * 偏移小于 0.22 键、或方向与该邻键方向夹角过大时不猜测，避免把正常点击改坏。
     */
    fun preferredNeighbors(letter: Char, dx: Float, dy: Float): List<Char> {
        if (!dx.isFinite() || !dy.isFinite()) return emptyList()
        val len = hypot(dx, dy)
        if (len < 0.22f) return emptyList()
        val i = indexOf(letter.lowercaseChar())
        if (i < 0) return emptyList()
        val ux = dx / len
        val uy = dy / len
        val scored = ArrayList<Pair<Char, Float>>(6)
        for (c in neighborLetters(letter)) {
            val j = indexOf(c)
            val nx = posX[j] - posX[i]
            val ny = posY[j] - posY[i]
            val d = hypot(nx, ny)
            if (d <= 0f) continue
            val align = (ux * nx + uy * ny) / d
            if (align > 0.55f) scored.add(c to align)
        }
        scored.sortByDescending { it.second }
        return scored.take(2).map { it.first }
    }
}
