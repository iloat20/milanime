package com.milanime

/**
 * 键盘、候选栏与面板的统一色板。
 * 深色模式按用户截图实测校准：近黑底板 #060606、深灰键帽 #2B2B2B、亮白主文字 #EEEEEE、
 * 禁用动作键 #3A3C3D；浅色（白天）模式按用户参考图实测校准：中性白底板 #F8F8F8、
 * 近白键帽 #FDFDFD、近黑主文字 #151515、中性灰分隔线 #E3E3E3。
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

    // 浅色（白天）模式：参考图像素实测
    const val LIGHT_PLATTER_RGB: Int = 0xF8F8F8
    const val LIGHT_PLATTER: Int = 0xFFF8F8F8.toInt()
    const val LIGHT_KEY_FILL: Int = 0xFFFDFDFD.toInt()
    const val LIGHT_KEY_PRESSED: Int = 0xFFE9E9E9.toInt()
    const val LIGHT_CANDIDATE_TEXT: Int = 0xFF151515.toInt()
    const val LIGHT_DIVIDER: Int = 0xFFE3E3E3.toInt()
    const val LIGHT_PREDICTION_CAPSULE: Int = 0xFFFDFDFD.toInt()

    // 深/浅色共用的系统动作蓝（Return / Go 等）
    const val SYSTEM_ACTION_BLUE: Int = 0xFF007AFF.toInt()
}
