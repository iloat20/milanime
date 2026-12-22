package com.milanime

/**
 * iOS 27 系统键盘实测色号（iPhone 17 Pro / iOS 27.2 模拟器逐像素测量）。
 * 作为键盘、候选栏与面板的统一色板，避免各绘制层继续散落旧版参考图色值。
 */
internal object KeyboardPalette {
    // 深色模式
    const val DARK_PLATTER_RGB: Int = 0x222223
    const val DARK_PLATTER: Int = 0xFF222223.toInt()
    const val DARK_KEY_FILL: Int = 0xFF1C1C1E.toInt()
    const val DARK_KEY_PRESSED: Int = 0xFF3A3A3C.toInt()
    const val DARK_CANDIDATE_TEXT: Int = 0xFFA3A3A4.toInt()
    const val DARK_DIVIDER: Int = 0xFF323235.toInt()
    const val DARK_PREDICTION_CAPSULE: Int = 0xFF737373.toInt()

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
