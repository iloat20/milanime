package com.milanime

import android.content.Context
import android.content.res.Configuration

/**
 * 设置页配色（v0.9.254）：跟随系统深浅色，替换原先写死的深色色号。
 * 深色色板保持原设置页视觉；浅色色板使用浅底深字，与 values / values-night 的主题资源同步。
 */
internal data class SettingsPalette(
    val bg: Int,
    val surface: Int,
    val surfaceAlt: Int,
    val border: Int,
    val borderSubtle: Int,
    val textPrimary: Int,
    val textSecondary: Int,
    val textHint: Int,
    val textMuted: Int,
    val textBody: Int,
    val textFooter: Int,
    val accent: Int,
    val onAccent: Int,
    val link: Int,
    val ok: Int,
    val warn: Int,
    val error: Int,
    val section: Int,
    val switchOffTrack: Int,
) {
    companion object {
        fun of(context: Context): SettingsPalette {
            val night = (context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
                Configuration.UI_MODE_NIGHT_YES
            return if (night) DARK else LIGHT
        }

        val DARK = SettingsPalette(
            bg = 0xFF050505.toInt(),
            surface = 0xFF1A1A1A.toInt(),
            surfaceAlt = 0xFF0A0A0A.toInt(),
            border = 0xFF333333.toInt(),
            borderSubtle = 0xFF2A2A2A.toInt(),
            textPrimary = 0xFFECECEC.toInt(),
            textSecondary = 0xFF8A8A8A.toInt(),
            textHint = 0xFF777777.toInt(),
            textMuted = 0xFF9A9A9A.toInt(),
            textBody = 0xFFCCCCCC.toInt(),
            textFooter = 0xFF999999.toInt(),
            accent = 0xFF5789DA.toInt(),
            onAccent = 0xFFFFFFFF.toInt(),
            link = 0xFF8FB6F0.toInt(),
            ok = 0xFF7BE0A8.toInt(),
            warn = 0xFFFFC46B.toInt(),
            error = 0xFFFF8A80.toInt(),
            section = 0xFF888888.toInt(),
            switchOffTrack = 0xFF2A2A2A.toInt(),
        )

        val LIGHT = SettingsPalette(
            bg = 0xFFF7F7F7.toInt(),
            surface = 0xFFFFFFFF.toInt(),
            surfaceAlt = 0xFFFFFFFF.toInt(),
            border = 0xFFD8D8D8.toInt(),
            borderSubtle = 0xFFE6E6E6.toInt(),
            textPrimary = 0xFF1C1C1C.toInt(),
            textSecondary = 0xFF5F5F5F.toInt(),
            textHint = 0xFF7A7A7A.toInt(),
            textMuted = 0xFF666666.toInt(),
            textBody = 0xFF333333.toInt(),
            textFooter = 0xFF666666.toInt(),
            accent = 0xFF2F6FD0.toInt(),
            onAccent = 0xFFFFFFFF.toInt(),
            link = 0xFF2F6FD0.toInt(),
            ok = 0xFF15803D.toInt(),
            warn = 0xFFB45309.toInt(),
            error = 0xFFC62828.toInt(),
            section = 0xFF5F5F5F.toInt(),
            switchOffTrack = 0xFFD0D0D0.toInt(),
        )
    }
}
