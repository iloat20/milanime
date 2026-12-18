package com.example.miniime

/** 按键命中结果：若落点在键间空隙，shiftX/shiftY 指向最近键内的钳制点偏移。 */
internal data class KeyHit<T>(val item: T, val shiftX: Float, val shiftY: Float)

/**
 * 键盘命中测试（纯 Kotlin，可 JVM 单测）：
 * 1. 精确命中任意键的矩形则直接返回；
 * 2. 落在键间空隙/行间距时，交给距离最近的键，并返回把指针平移进该键的偏移，
 *    后续 MOVE/UP 使用同一偏移，消除布局 margin 造成的死区。
 */
internal inline fun <T> locateKey(
    keys: List<T>, x: Float, y: Float,
    left: (T) -> Float, top: (T) -> Float, right: (T) -> Float, bottom: (T) -> Float,
): KeyHit<T>? {
    if (keys.isEmpty()) return null
    for (k in keys) {
        if (x >= left(k) && x <= right(k) && y >= top(k) && y <= bottom(k)) {
            return KeyHit(k, 0f, 0f)
        }
    }
    var best: T? = null
    var bestShiftX = 0f
    var bestShiftY = 0f
    var bestDist = Float.MAX_VALUE
    for (k in keys) {
        val cx = x.coerceIn(left(k), right(k))
        val cy = y.coerceIn(top(k), bottom(k))
        val dx = x - cx
        val dy = y - cy
        val dist = dx * dx + dy * dy
        if (dist < bestDist) {
            bestDist = dist
            best = k
            bestShiftX = cx - x
            bestShiftY = cy - y
        }
    }
    val hit = best ?: return null
    return KeyHit(hit, bestShiftX, bestShiftY)
}
