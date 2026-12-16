package com.example.miniime

import android.content.Context

/** 本地偏好（SharedPreferences，无权限）：键盘高度、候选个数上限、按键预览。 */
object Prefs {
    private const val FILE = "miniime_prefs"
    private const val KEY_HEIGHT = "kb_height_scale"
    private const val KEY_CAND_MAX = "cand_max"
    private const val KEY_PREVIEW = "key_preview"

    fun heightScale(ctx: Context): Float =
        ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE).getFloat(KEY_HEIGHT, 1f).coerceIn(0.85f, 1.15f)

    fun setHeightScale(ctx: Context, v: Float) {
        ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE).edit().putFloat(KEY_HEIGHT, v).apply()
    }

    /** 候选栏固定显示个数：4 或 5（固定槽位，不再按候选宽度伸缩） */
    fun candMax(ctx: Context): Int =
        ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE).getInt(KEY_CAND_MAX, 5).let { if (it <= 4) 4 else 5 }

    fun setCandMax(ctx: Context, v: Int) {
        ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE).edit().putInt(KEY_CAND_MAX, if (v <= 4) 4 else 5).apply()
    }

    fun keyPreview(ctx: Context): Boolean =
        ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE).getBoolean(KEY_PREVIEW, true)

    fun setKeyPreview(ctx: Context, v: Boolean) {
        ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE).edit().putBoolean(KEY_PREVIEW, v).apply()
    }
}