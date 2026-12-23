package com.milanime

import android.content.Context
import android.content.SharedPreferences

/** 本地偏好（SharedPreferences，无权限）：键盘高度、候选个数上限、按键预览。 */
object Prefs {
    // 兼容旧版已落盘的 SharedPreferences 文件名：保留 "milanime_prefs" 以延续既有学习/设置数据，不迁移
    private const val FILE = "milanime_prefs"

    /**
     * 输入法服务运行在独立 :ime 进程，设置页在主进程；兼容文件名 milanime_prefs 由两边共同读写。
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
    private const val KEY_BLUR_PX = "blur_strength_px"
    private const val KEY_BLUR_DP_LEGACY = "blur_strength_dp"
    private const val KEY_CORNERS = "kb_corners"
    private const val KEY_PREDICTION = "prediction_enabled"
    private const val KEY_LEARNING = "learning_enabled"
    private const val KEY_FUZZY = "fuzzy_pinyin_enabled"
    private const val KEY_AUTOCORRECT = "autocorrect_enabled"
    private const val KEY_NEURAL_RERANK = "neural_rerank_enabled"
    private const val KEY_CAND_FONT = "cand_font_sp"
    private const val KEY_DIAG_TOAST = "diag_toast"
    private const val KEY_DIAG_TOAST_COUNT = "diag_toast_count"
    private const val KEY_FAIL_TOAST_COUNT = "fail_toast_count"
    private const val KEY_TOASTED_VERSION = "toasted_version_code"

    /** 液态玻璃面板不透明度：0（更通透）~ 100（更实），默认 50 呈现高透明 Liquid Glass */
    fun bgOpacity(ctx: Context): Int =
        prefs(ctx).getInt(KEY_BG_OPACITY, 50).coerceIn(0, 100)

    fun setBgOpacity(ctx: Context, v: Int) {
        prefs(ctx).edit().putInt(KEY_BG_OPACITY, v.coerceIn(0, 100)).commit()
    }

    /** 高斯模糊半径（px），0 关闭，上限 150px；仅在系统支持局部窗口模糊时生效。 */
    fun blurPx(ctx: Context): Int {
        val p = prefs(ctx)
        if (p.contains(KEY_BLUR_PX)) {
            return p.getInt(KEY_BLUR_PX, defaultBlurPx(ctx))
                .coerceIn(0, GlassSettingsPolicy.MAX_BLUR_PX)
        }
        // 兼容 v0.9.140 及更早的 dp 落盘值：按当前密度换算成像素并封顶 150px
        val legacyDp = p.getInt(KEY_BLUR_DP_LEGACY, GlassSettingsPolicy.LEGACY_DEFAULT_BLUR_DP)
        return GlassSettingsPolicy.legacyDpToBlurPx(legacyDp, ctx.resources.displayMetrics.density)
    }

    fun defaultBlurPx(ctx: Context): Int = GlassSettingsPolicy.legacyDpToBlurPx(
        GlassSettingsPolicy.LEGACY_DEFAULT_BLUR_DP,
        ctx.resources.displayMetrics.density,
    )

    fun setBlurPx(ctx: Context, v: Int) {
        prefs(ctx).edit()
            .putInt(KEY_BLUR_PX, v.coerceIn(0, GlassSettingsPolicy.MAX_BLUR_PX))
            .remove(KEY_BLUR_DP_LEGACY)
            .commit()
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
            .putInt(KEY_BLUR_PX, defaultBlurPx(ctx))
            .remove(KEY_BLUR_DP_LEGACY)
            .putBoolean(KEY_CORNERS, false)
            .apply()
    }

    fun heightScale(ctx: Context): Float {
        val v = prefs(ctx)
            .getFloat(KEY_HEIGHT, PreferenceRules.HEIGHT_DEFAULT)
        
        // 旧版档位 0.9 / 1.08 / 旧默认 1.10 / 1.18 统一迁移到 v0.9.120 新默认 1.00
        return PreferenceRules.normalizeHeightScale(v)
    }

    fun setHeightScale(ctx: Context, v: Float) {
        prefs(ctx).edit().putFloat(KEY_HEIGHT, v.coerceIn(PreferenceRules.HEIGHT_MIN, PreferenceRules.HEIGHT_MAX)).apply()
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
        return PreferenceRules.CAND_FONT_DEFAULT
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

    /** 是否启用本地神经整句重排（v0.9.96 按用户要求恢复默认开启；设置页仍可手动关闭；权重缺失时自动回退） */
    fun neuralRerankEnabled(ctx: Context): Boolean =
        prefs(ctx).getBoolean(KEY_NEURAL_RERANK, true)

    fun setNeuralRerankEnabled(ctx: Context, v: Boolean) {
        prefs(ctx).edit().putBoolean(KEY_NEURAL_RERANK, v).apply()
    }

    /**
     * 常规启动气泡：默认关闭。键盘能正常弹出时气泡只是噪音，
     * 只有在设置页手动打开、或出现失败时（见 [consumeFailureToast]）才提示。
     */
    fun diagToastEnabled(ctx: Context): Boolean = prefs(ctx).getBoolean(KEY_DIAG_TOAST, false)

    fun setDiagToastEnabled(ctx: Context, v: Boolean) {
        prefs(ctx).edit().putBoolean(KEY_DIAG_TOAST, v).apply()
    }

    /** 消耗一次常规气泡配额；返回本次是否还需要显示。 */
    fun consumeDiagToast(ctx: Context): Boolean {
        if (!diagToastEnabled(ctx)) return false
        val n = prefs(ctx).getInt(KEY_DIAG_TOAST_COUNT, 0)
        if (n >= 30) {
            prefs(ctx).edit().putBoolean(KEY_DIAG_TOAST, false).apply()
            return false
        }
        prefs(ctx).edit().putInt(KEY_DIAG_TOAST_COUNT, n + 1).apply()
        return true
    }

    /**
     * 失败气泡：键盘真的起不来时必须给用户一条反馈通道（此时任何成功态 UI 都不可信）。
     * 与常规气泡独立计数、独立配额，最多 10 次，避免异常循环刷屏。
     */
    fun consumeFailureToast(ctx: Context): Boolean {
        val n = prefs(ctx).getInt(KEY_FAIL_TOAST_COUNT, 0)
        if (n >= 10) return false
        prefs(ctx).edit().putInt(KEY_FAIL_TOAST_COUNT, n + 1).apply()
        return true
    }

    /** 升级后首次启动提示一次版本号：证明新包装上了、服务确实被系统调用到。 */
    fun consumeVersionToast(ctx: Context, versionCode: Int): Boolean {
        if (prefs(ctx).getInt(KEY_TOASTED_VERSION, -1) == versionCode) return false
        prefs(ctx).edit().putInt(KEY_TOASTED_VERSION, versionCode).apply()
        return true
    }

    fun keyPreview(ctx: Context): Boolean =
        prefs(ctx).getBoolean(KEY_PREVIEW, true)

    fun setKeyPreview(ctx: Context, v: Boolean) {
        prefs(ctx).edit().putBoolean(KEY_PREVIEW, v).apply()
    }

    /** 模糊音开关（zh/z、ch/c、sh/s、n/l、f/h、r/l、an/ang、en/eng、in/ing、ian/iang、uan/uang、un/ong），默认全开并覆盖全拼/简拼/混合简拼 */
    fun fuzzyPinyinEnabled(ctx: Context): Boolean =
        prefs(ctx).getBoolean(KEY_FUZZY, true)

    fun setFuzzyPinyinEnabled(ctx: Context, v: Boolean) {
        prefs(ctx).edit().putBoolean(KEY_FUZZY, v).apply()
    }

    /** 自动纠正拼音笔误开关（相邻键误触/字母颠倒/漏打多打），默认开启；关闭后不生成也不合并纠错候选 */
    fun autocorrectEnabled(ctx: Context): Boolean =
        prefs(ctx).getBoolean(KEY_AUTOCORRECT, true)

    fun setAutocorrectEnabled(ctx: Context, v: Boolean) {
        prefs(ctx).edit().putBoolean(KEY_AUTOCORRECT, v).apply()
    }
}