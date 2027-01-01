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

    // 深色透明磨砂玻璃（v0.9.268）：背板只做半透明暗色遮罩，真实模糊由 GlassBlurWindow 承担；
    // 键帽为 15% 白色半透明，背景色彩（红/绿/蓝）透出后形成截图里的染色玻璃键。
    /** 深色透明背板基色（0x00RRGGBB，叠在背景模糊层之上） */
    const val DARK_GLASS_PANEL_RGB: Int = 0x0E0F11
    /** 键帽半透明白色（15% 白，背景色透出） */
    const val DARK_GLASS_KEY_FILL: Int = 0x26FFFFFF
    /** 键帽 0.8dp 细边（12% 白，勾出轮廓） */
    const val DARK_GLASS_KEY_STROKE: Int = 0x1FFFFFFF
    /** 工具栏圆钮底色（与键帽同一层半透明白） */
    const val DARK_GLASS_TOOL_FILL: Int = 0x26FFFFFF
    const val DARK_GLASS_TOOL_PRESSED: Int = 0x40FFFFFF
    /** 候选分隔线 / 拼音角标 / 禁用态 */
    const val DARK_GLASS_DIVIDER: Int = 0x33FFFFFF
    const val DARK_GLASS_SUB_TEXT: Int = 0xB3FFFFFF.toInt()
    const val DARK_GLASS_ACTION_DISABLED: Int = 0x33FFFFFF
    const val DARK_GLASS_ACTION_DISABLED_TEXT: Int = 0x80FFFFFF.toInt()
    /** 展开候选网格在没有原生 Backdrop 时的深色半透明底 */
    const val DARK_GLASS_EXPANDED_BG: Int = 0xE60E0F11.toInt()
    /** 展开候选网格叠加原生 Backdrop 后的更透底 */
    const val DARK_GLASS_BACKDROP_BG: Int = 0x8C0E0F11.toInt()
    /** 键帽顶部镜面高光（v0.9.274）：自上沿向下渐隐，给半透明键帽一点受光/厚度感 */
    const val DARK_GLASS_KEY_SHEEN_TOP: Int = 0x1FFFFFFF
    /** 面板柔边（由外向内三层渐淡，替代会勾出亮弧的单条发丝线） */
    const val DARK_GLASS_RIM_OUTER: Int = 0x0EFFFFFF
    const val DARK_GLASS_RIM_MID: Int = 0x08FFFFFF
    const val DARK_GLASS_RIM_INNER: Int = 0x04FFFFFF

    // 浅色（白天）实色回退模式：参考图像素实测
    const val LIGHT_PLATTER_RGB: Int = 0xF8F8F8
    const val LIGHT_PLATTER: Int = 0xFFF8F8F8.toInt()
    const val LIGHT_KEY_FILL: Int = 0xFFFDFDFD.toInt()
    const val LIGHT_KEY_PRESSED: Int = 0xFFE9E9E9.toInt()
    const val LIGHT_CANDIDATE_TEXT: Int = 0xFF151515.toInt()
    const val LIGHT_DIVIDER: Int = 0xFFE3E3E3.toInt()
    const val LIGHT_PREDICTION_CAPSULE: Int = 0xFFFDFDFD.toInt()

    // 浅色透明磨砂玻璃（v0.9.273）：与深色同一套结构（半透明背板 + 背后真模糊 + 半透明键帽 + 顶部柔边），
    // 键帽改为半透明白，背景色彩经模糊后淡淡透出；文字仍用近黑 #151515 保证可读。
    /** 键帽半透明白（v0.9.275 调至约 55% 白：对比参考图，背景色/模糊光斑要能透过键帽） */
    const val LIGHT_GLASS_KEY_FILL: Int = 0x8CFFFFFF.toInt()
    /** 键帽 0.8dp 细边（v0.9.275 由 8% 黑线改为 40% 白玻璃高光边，去掉参考图里没有的灰黑描边） */
    const val LIGHT_GLASS_KEY_STROKE: Int = 0x66FFFFFF
    /** 工具栏圆钮底色（与键帽同一层半透明白） */
    const val LIGHT_GLASS_TOOL_FILL: Int = 0x8CFFFFFF.toInt()
    const val LIGHT_GLASS_TOOL_PRESSED: Int = 0xB8FFFFFF.toInt()
    /** 候选分隔线 / 拼音角标 / 禁用态 */
    const val LIGHT_GLASS_DIVIDER: Int = 0x1F000000
    const val LIGHT_GLASS_SUB_TEXT: Int = 0xFF6E7276.toInt()
    const val LIGHT_GLASS_ACTION_DISABLED: Int = 0x66FFFFFF
    const val LIGHT_GLASS_ACTION_DISABLED_TEXT: Int = 0xFF8C9093.toInt()
    /** 展开候选网格在没有原生 Backdrop 时的浅色半透明底 */
    const val LIGHT_GLASS_EXPANDED_BG: Int = 0xE6F8F8F8.toInt()
    /** 展开候选网格叠加原生 Backdrop 后的更透底 */
    const val LIGHT_GLASS_BACKDROP_BG: Int = 0x8CF8F8F8.toInt()
    /** 键帽顶部镜面高光（v0.9.274）：半透明白底上再叠一层由亮到透明的顶光（v0.9.275 收淡避免压成实白） */
    const val LIGHT_GLASS_KEY_SHEEN_TOP: Int = 0x29FFFFFF
    /** 浅色面板顶部柔边（白色高光由外向内渐淡，与深色同一套三层结构） */
    const val LIGHT_GLASS_RIM_OUTER: Int = 0x80FFFFFF.toInt()
    const val LIGHT_GLASS_RIM_MID: Int = 0x4DFFFFFF
    const val LIGHT_GLASS_RIM_INNER: Int = 0x24FFFFFF

    // 深/浅色共用的系统动作蓝（Return / Go 等）
    const val SYSTEM_ACTION_BLUE: Int = 0xFF007AFF.toInt()
}
