package com.milanime

/** 键帽文字几何：主字/副字 hint/数字/符号全部按键帽真实视觉中心居中（X 不叠加 padding，不依赖 Paint.Align.LEFT 偏移）。 */
object KeyTextGeometry {
    data class Cap(val left: Float, val top: Float, val right: Float, val bottom: Float) {
        val centerX: Float get() = (left + right) / 2f
        val centerY: Float get() = (top + bottom) / 2f
    }
    fun capRect(left: Float, top: Float, right: Float, bottom: Float): Cap = Cap(left, top, right, bottom)
    /** Paint.Align.CENTER 时 drawText 的 x 坐标就是文字几何中心。 */
    fun labelCenterX(left: Float, right: Float, @Suppress("UNUSED_PARAMETER") label: String): Float = (left + right) / 2f
    fun hintCenterX(left: Float, right: Float, @Suppress("UNUSED_PARAMETER") hint: String): Float = (left + right) / 2f
}
