package com.milanime

/**
 * 剪贴板面板内容配色（v0.9.86，纯 Kotlin，可在 JVM 单测断言浅/深主题同色系）。
 *
 * 面板基底不再由剪贴板自绘：直接复用键盘同一块 panel 背景（glass tint / opacity / backdrop blur / 圆角），
 * 跟随键盘深浅色；这里只定义内容层（卡片 / 文字 / 图标 / 操作面板）的颜色。
 */
object ClipPanelTheme {
    data class Colors(
        /** 是否深色主题 */
        val dark: Boolean,
        /** 卡片渐变色与描边（浅色白卡 / 深色半透明玻璃卡） */
        val cardTop: Int,
        val cardBottom: Int,
        val cardStroke: Int,
        /** 弹出操作面板底色 / 描边 */
        val sheetBg: Int,
        val sheetStroke: Int,
        /** 文本与强调色 */
        val textPrimary: Int,
        val textSecondary: Int,
        val accent: Int,
        val danger: Int,
        /** 操作面板遮罩 */
        val scrim: Int
    )

    fun forDark(dark: Boolean): Colors = if (dark) DARK else LIGHT

    /** 浅色：白色圆角卡片 + 深色文字（压在键盘同款浅色玻璃面板上） */
    val LIGHT = Colors(
        dark = false,
        cardTop = 0xFFFFFFFF.toInt(),
        cardBottom = 0xFFFBFBFD.toInt(),
        cardStroke = 0x14000000,
        sheetBg = 0xFFFFFFFF.toInt(),
        sheetStroke = 0x14000000,
        textPrimary = 0xFF1B1B20.toInt(),
        textSecondary = 0xFF7A7A86.toInt(),
        accent = 0xFF3D6FD6.toInt(),
        danger = 0xFFD14B4B.toInt(),
        scrim = 0x66000000
    )

    /** 深色：半透明白 tint 玻璃卡（细描边）+ 浅色文字 */
    val DARK = Colors(
        dark = true,
        cardTop = 0x2BFFFFFF,
        cardBottom = 0x14FFFFFF,
        cardStroke = 0x30FFFFFF,
        sheetBg = 0xFF17171C.toInt(),
        sheetStroke = 0x33FFFFFF,
        textPrimary = 0xFFF3F5F8.toInt(),
        textSecondary = 0xA6FFFFFF.toInt(),
        accent = 0xFF8FB6F0.toInt(),
        danger = 0xFFEF9A9A.toInt(),
        scrim = 0x99000000.toInt()
    )
}
