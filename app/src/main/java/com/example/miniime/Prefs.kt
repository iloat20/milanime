package com.example.miniime

import android.content.Context
import android.content.SharedPreferences

/** 本地偏好（SharedPreferences，无权限）：键盘高度、候选个数上限、按键预览。 */
object Prefs {
    private const val FILE = "miniime_prefs"

    /**
     * 输入法服务运行在独立 :ime 进程，设置页在主进程；miniime_prefs 由两边共同读写。
     * MODE_MULTI_PROCESS 已废弃但 ContextImpl 仍会在每次读取时按文件 mtime 重载，
     * 是零权限前提下让设置改动对 :ime 进程即时生效的最小改动。
     */
    @Suppress("DEPRECATION")
    private val CROSS_PROCESS_MODE = Context.MODE_PRIVATE or Context.MODE_MULTI_PROCESS

    fun prefs(ctx: Context): SharedPreferences = ctx.getSharedPreferences(FILE, CROSS_PROCESS_MODE)
    fun prefs(ctx: Context, name: String): SharedPreferences = ctx.getSharedPreferences(name, CROSS_PROCESS_MODE)
    private const val KEY_HEIGHT = "kb_height_scale"
    private const val KEY_CAND_MAX = "cand_max"
    private const val KEY_PREVIEW = "key_preview"
    private const val KEY_BG_OPACITY = "bg_opacity"
    private const val KEY_BLUR_DP = "blur_strength_dp"
    private const val KEY_CORNERS = "kb_corners"
    private const val KEY_PREDICTION = "prediction_enabled"
    private const val KEY_LEARNING = "learning_enabled"
    private const val KEY_NEURAL_RERANK = "neural_rerank_enabled"
    private const val KEY_CAND_FONT = "cand_font_sp"
    private const val KEY_FULL_KEYBOARD = "full_keyboard_enabled"

    /** 液态玻璃面板不透明度：0（更通透）~ 100（更实），默认 50 呈现高透明 Liquid Glass */
    fun bgOpacity(ctx: Context): Int =
        prefs(ctx).getInt(KEY_BG_OPACITY, 50).coerceIn(0, 100)

    fun setBgOpacity(ctx: Context, v: Int) {
        prefs(ctx).edit().putInt(KEY_BG_OPACITY, v.coerceIn(0, 100)).apply()
    }

    /** 高斯模糊强度（dp），仅在系统支持局部窗口模糊时生效，默认 44 */
    fun blurDp(ctx: Context): Int =
        prefs(ctx).getInt(KEY_BLUR_DP, 44).coerceIn(0, 120)

    fun setBlurDp(ctx: Context, v: Int) {
        prefs(ctx).edit().putInt(KEY_BLUR_DP, v.coerceIn(0, 120)).apply()
    }

    /** 键盘面板顶部圆角开关，默认关闭（与参考截图的方底一致） */
    fun corners(ctx: Context): Boolean =
        prefs(ctx).getBoolean(KEY_CORNERS, false)

    fun setCorners(ctx: Context, v: Boolean) {
        prefs(ctx).edit().putBoolean(KEY_CORNERS, v).apply()
    }

    /** 恢复通透/透明度设置默认值（不动其他设置） */
    fun resetAppearance(ctx: Context) {
        prefs(ctx).edit()
            .putInt(KEY_BG_OPACITY, 50)
            .putInt(KEY_BLUR_DP, 44)
            .putBoolean(KEY_CORNERS, false)
            .apply()
    }

    fun heightScale(ctx: Context): Float {
        val v = prefs(ctx)
            .getFloat(KEY_HEIGHT, PreferenceRules.HEIGHT_DEFAULT)
        
        // 旧版「紧凑 0.9 / 标准 1.0 / 高 1.08」与旧默认 1.18 统一迁移到当前默认 1.10
        return PreferenceRules.normalizeHeightScale(v)
    }

    fun setHeightScale(ctx: Context, v: Float) {
        prefs(ctx).edit().putFloat(KEY_HEIGHT, v.coerceIn(0.9f, 1.4f)).apply()
    }

    /**
     * 候选栏固定显示个数：4~8（默认 8）。
     * 修正：旧实现把用户手选的 6 误判为旧默认并强制成 8，导致设置页选「6 个」永远不生效；
     * 现在 4~8 原样保留，只有损坏/越界值回退默认 8。
     */
    fun candMax(ctx: Context): Int {
        val raw = prefs(ctx)
            .getInt(KEY_CAND_MAX, PreferenceRules.CAND_DEFAULT)
        return PreferenceRules.normalizeCandMax(raw)
    }

    fun setCandMax(ctx: Context, v: Int) {
        prefs(ctx).edit().putInt(KEY_CAND_MAX, v.coerceIn(4, 8)).apply()
    }

    /** 候选字号（sp）：默认 17.5sp，范围 12~18sp，步进 0.5sp。 */
    fun candFontSp(ctx: Context): Float {
        val raw = prefs(ctx)
            .getFloat(KEY_CAND_FONT, PreferenceRules.CAND_FONT_DEFAULT)
        return PreferenceRules.normalizeCandFontSp(raw)
    }

    fun setCandFontSp(ctx: Context, v: Float) {
        val normalized = PreferenceRules.normalizeCandFontSp(v)
        prefs(ctx).edit().putFloat(KEY_CAND_FONT, normalized).apply()
    }

    /** 上屏后是否显示下一词联想（默认开；关闭后不再请求/展示联想候选） */
    fun predictionEnabled(ctx: Context): Boolean =
        prefs(ctx).getBoolean(KEY_PREDICTION, true)

    fun setPredictionEnabled(ctx: Context, v: Boolean) {
        prefs(ctx).edit().putBoolean(KEY_PREDICTION, v).apply()
    }

    /** 是否允许本地学习（词频、自动造词、本地联想词对）；默认开，敏感输入框始终临时关闭 */
    fun learningEnabled(ctx: Context): Boolean =
        prefs(ctx).getBoolean(KEY_LEARNING, true)

    fun setLearningEnabled(ctx: Context, v: Boolean) {
        prefs(ctx).edit().putBoolean(KEY_LEARNING, v).apply()
    }

    /** 是否启用本地神经整句重排（4M int8 模型，默认开；模型缺失时引擎自动回退） */
    fun neuralRerankEnabled(ctx: Context): Boolean =
        prefs(ctx).getBoolean(KEY_NEURAL_RERANK, true)

    fun setNeuralRerankEnabled(ctx: Context, v: Boolean) {
        prefs(ctx).edit().putBoolean(KEY_NEURAL_RERANK, v).apply()
    }

    /**
     * 是否尝试完整外观（Compose 键盘表面）。默认关闭：先保证键盘一定能弹出。
     * 只有用户在安全键盘上主动点「试完整外观」才会置为 true；完整外观构建/首帧失败时自动复位。
     */
    fun fullKeyboardEnabled(ctx: Context): Boolean =
        prefs(ctx).getBoolean(KEY_FULL_KEYBOARD, false)

    fun setFullKeyboardEnabled(ctx: Context, v: Boolean) {
        prefs(ctx).edit().putBoolean(KEY_FULL_KEYBOARD, v).apply()
    }

    fun keyPreview(ctx: Context): Boolean =
        prefs(ctx).getBoolean(KEY_PREVIEW, true)

    fun setKeyPreview(ctx: Context, v: Boolean) {
        prefs(ctx).edit().putBoolean(KEY_PREVIEW, v).apply()
    }
}