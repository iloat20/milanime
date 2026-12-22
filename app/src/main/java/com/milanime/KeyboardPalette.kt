package com.milanime

/**
 * 键盘、候选栏与面板的统一色板。
 * 深色模式按用户截图实测校准：近黑底板 #060606、深灰键帽 #2B2B2B、亮白主文字 #EEEEEE、
 * 禁用动作键 #3A3C3D；浅色模式沿用 iOS 27 键盘实测值。
 */
internal object KeyboardPalette {
    // 深色模式（截图实测：#060606 底板 / #2B2B2B 键帽 / #EEEEEE 文字 / #3A3C3D 禁用动作键）
    const val DARK_PLATTER_RGB: Int = 0x060606
    const val DARK_PLATTER: Int = 0xFF060606.toInt()
    const val DARK_KEY_FILL: Int = 0xFF2B2B2B.toInt()
    const val DARK_KEY_PRESSED: Int = 0xFF3C3C3C.toInt()
    const val DARK_CANDIDATE_TEXT: Int = 0xFFEEEEEE.toInt()
    const val DARK_DIVIDER: Int = 0xFF2B2B2B.toInt()
    const val DARK_PREDICTION_CAPSULE: Int = 0xFF3A3A3D.toInt()
    const val DARK_ACTION_DISABLED: Int = 0xFF3A3C3D.toInt()
    const val DARK_ACTION_DISABLED_TEXT: Int = 0xFF737576.toInt()

    // 浅色模式
    const val LIGHT_PLATTER_RGB: Int = 0xE2E3E8
    const val LIGHT_PLATTER: Int = 0xFFE2E3E8.toInt()
    const val LIGHT_KEY_FILL: Int = 0xFFFFFFFF.toInt()
    const val LIGHT_KEY_PRESSED: Int = 0xFFD8DCE4.toInt()
    const val LIGHT_CANDIDATE_TEXT: Int = 0xFF4A4A4C.toInt()
    const val LIGHT_DIVIDER: Int = 0xFFD3D4D9.toInt()
    const val LIGHT_PREDICTION_CAPSULE: Int = 0xFFEBEDF0.toInt()

    // 深/浅色共用的系统动作蓝（Return / Go 等）
    const val SYSTEM_ACTION_BLUE: Int = 0xFF007AFF.toInt()
}
