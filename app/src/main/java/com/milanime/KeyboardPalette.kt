package com.milanime

/**
 * 键盘、候选栏与面板的统一色板。
 * 深色模式按用户截图实测校准（v0.9.248）：深灰底板 #2C2E2F、浅灰字母/空格键帽 #5C5E5F、
 * 深灰功能键帽 #3A3C3D、亮白主文字 #FFFFFF、蓝色动作键 #5789DA。
 * 浅色（白天）模式按用户参考图实测校准：中性白底板 #F8F8F8、近白键帽 #FDFDFD、
 * 近黑主文字 #151515、中性灰分隔线 #E3E3E3。
 */
internal object KeyboardPalette {
    // 深色模式（截图实测：#2C2E2F 底板 / #5C5E5F 字母与空格键 / #3A3C3D 功能键 / #FFFFFF 文字 / #5789DA 动作蓝）
    const val DARK_PLATTER_RGB: Int = 0x2C2E2F
    const val DARK_PLATTER: Int = 0xFF2C2E2F.toInt()
    /** 字母键与空格键帽：#5C5E5F */
    const val DARK_KEY_FILL: Int = 0xFF5C5E5F.toInt()
    /** 功能键帽（Shift/退格/123/逗号/拼英）与工具栏圆钮：#3A3C3D */
    const val DARK_KEY_FUNCTION: Int = 0xFF3A3C3D.toInt()
    const val DARK_KEY_PRESSED: Int = 0xFF4A4C4E.toInt()
    const val DARK_CANDIDATE_TEXT: Int = 0xFFFFFFFF.toInt()
    const val DARK_DIVIDER: Int = 0xFF4A4C4E.toInt()
    const val DARK_PREDICTION_CAPSULE: Int = 0xFF3A3C3D.toInt()
    const val DARK_ACTION_DISABLED: Int = 0xFF3A3C3D.toInt()
    const val DARK_ACTION_DISABLED_TEXT: Int = 0xFF8A8C8D.toInt()
    /** 深色模式动作键蓝（截图实测 #5789DA） */
    const val DARK_ACTION_BLUE: Int = 0xFF5789DA.toInt()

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
