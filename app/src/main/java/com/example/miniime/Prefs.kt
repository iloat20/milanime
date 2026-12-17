package com.example.miniime

import android.content.Context

/** 本地偏好（SharedPreferences，无权限）：键盘高度、候选个数上限、按键预览。 */
object Prefs {
    private const val FILE = "miniime_prefs"
    private const val KEY_HEIGHT = "kb_height_scale"
    private const val KEY_CAND_MAX = "cand_max"
    private const val KEY_PREVIEW = "key_preview"
    private const val KEY_BG_OPACITY = "bg_opacity"
    private const val KEY_BLUR_DP = "blur_strength_dp"
    private const val KEY_CORNERS = "kb_corners"
    private const val KEY_PREDICTION = "prediction_enabled"

    /** 液态玻璃面板不透明度：0（更通透）~ 100（更实），默认 50 呈现高透明 Liquid Glass */
    fun bgOpacity(ctx: Context): Int =
        ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE).getInt(KEY_BG_OPACITY, 50).coerceIn(0, 100)

    fun setBgOpacity(ctx: Context, v: Int) {
        ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE).edit().putInt(KEY_BG_OPACITY, v.coerceIn(0, 100)).apply()
    }

    /** 高斯模糊强度（dp），仅在系统支持局部窗口模糊时生效，默认 44 */
    fun blurDp(ctx: Context): Int =
        ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE).getInt(KEY_BLUR_DP, 44).coerceIn(0, 120)

    fun setBlurDp(ctx: Context, v: Int) {
        ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE).edit().putInt(KEY_BLUR_DP, v.coerceIn(0, 120)).apply()
    }

    /** 键盘面板顶部圆角开关，默认关闭（与参考截图的方底一致） */
    fun corners(ctx: Context): Boolean =
        ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE).getBoolean(KEY_CORNERS, false)

    fun setCorners(ctx: Context, v: Boolean) {
        ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE).edit().putBoolean(KEY_CORNERS, v).apply()
    }

    /** 恢复通透/透明度设置默认值（不动其他设置） */
    fun resetAppearance(ctx: Context) {
        ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE).edit()
            .putInt(KEY_BG_OPACITY, 50)
            .putInt(KEY_BLUR_DP, 44)
            .putBoolean(KEY_CORNERS, false)
            .apply()
    }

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

    /** 上屏后是否显示下一词联想（默认开；关闭后不再请求/展示联想候选） */
    fun predictionEnabled(ctx: Context): Boolean =
        ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE).getBoolean(KEY_PREDICTION, true)

    fun setPredictionEnabled(ctx: Context, v: Boolean) {
        ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE).edit().putBoolean(KEY_PREDICTION, v).apply()
    }

    fun keyPreview(ctx: Context): Boolean =
        ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE).getBoolean(KEY_PREVIEW, true)

    fun setKeyPreview(ctx: Context, v: Boolean) {
        ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE).edit().putBoolean(KEY_PREVIEW, v).apply()
    }
}