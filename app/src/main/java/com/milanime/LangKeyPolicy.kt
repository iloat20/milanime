package com.milanime

/** 底行「拼/英」语言切换键的宽度与文字/箭头排布（键帽内留白，避免贴边拥挤）。 */
object LangKeyPolicy {
    /** 参考截图底行：语言键与逗号键同宽（126px / 标准键 104px = 1.21），空格吸收其余宽度。 */
    const val LANG_WEIGHT = 1.21f
    const val SPACE_WEIGHT = 4.40f
    const val ACTIVE_FONT_RATIO = 0.285f
    const val OTHER_FONT_RATIO = 0.195f
    const val ARC_RADIUS_RATIO = 0.060f
    const val HORIZONTAL_PAD_DP = 4.5f
    fun activeFontPx(keyH: Float): Float = keyH * ACTIVE_FONT_RATIO
    fun otherFontPx(keyH: Float): Float = keyH * OTHER_FONT_RATIO
    fun arcRadiusPx(keyH: Float): Float = keyH * ARC_RADIUS_RATIO
    /** 上下错位分列：主字偏左上，副字偏右下，弧线缩小放右上，三者互不重叠 */
    fun activeCenterX(cx: Float, keyW: Float): Float = cx - keyW * 0.13f
    fun otherCenterX(cx: Float, keyW: Float): Float = cx + keyW * 0.13f
    fun activeBaselineY(cy: Float, keyH: Float): Float = cy - keyH * 0.07f
    fun otherBaselineY(cy: Float, keyH: Float): Float = cy + keyH * 0.19f
    /** 两个汉字字形及弧线均在键帽内并保留左右留白 */
    fun contentFits(keyW: Float, keyH: Float, density: Float): Boolean {
        val pad = HORIZONTAL_PAD_DP * density
        val active = activeFontPx(keyH)
        val other = otherFontPx(keyH)
        val cx = keyW / 2f
        val activeLeft = activeCenterX(cx, keyW) - active * 0.5f
        val otherRight = otherCenterX(cx, keyW) + other * 0.5f
        val arcRight = keyW / 2f + keyW * 0.11f + keyH * 0.11f + arcRadiusPx(keyH)
        val top = activeBaselineY(keyH / 2f, keyH) - active * 0.88f
        val bottom = otherBaselineY(keyH / 2f, keyH) + other * 0.15f
        return activeLeft >= pad && otherRight <= keyW - pad && arcRight <= keyW - pad &&
            top >= 2f * density && bottom <= keyH - 2f * density
    }
}
