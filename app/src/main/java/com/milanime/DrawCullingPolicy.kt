package com.milanime

/**
 * 纯 Kotlin 绘制裁剪判定（无 Android 依赖，JVM 可直接单测）：
 * 键盘只有局部脏区时，跳过与 clip 不相交的键，减少无谓的 drawRoundRect/drawText/drawPath 调用。
 * 边界按半开区间处理：恰好贴边不算相交。
 */
internal object DrawCullingPolicy {
    fun isValidClip(left: Int, top: Int, right: Int, bottom: Int): Boolean =
        right > left && bottom > top

    fun intersects(
        left: Float,
        top: Float,
        right: Float,
        bottom: Float,
        clipLeft: Int,
        clipTop: Int,
        clipRight: Int,
        clipBottom: Int,
    ): Boolean {
        if (right <= left || bottom <= top) return false
        return right > clipLeft && left < clipRight && bottom > clipTop && top < clipBottom
    }
}
