package com.milanime

import android.content.Context
import android.content.SharedPreferences

/** 本地偏好（SharedPreferences，无权限）：键盘高度、候选个数上限、按键预览。 */
object Prefs {
    // 兼容旧版已落盘的 SharedPreferences 文件名：保留 "milanime_prefs" 以延续既有学习/设置数据，不迁移
    private const val FILE = "milanime_prefs"

    /**
     * 输入法服务与设置页当前同进程（AndroidManifest 未声明 android:process），共用 milanime_prefs。
     * 同进程 MODE_PRIVATE 即可共享同一份内存缓存与落盘；若未来拆分为多进程，需改用显式跨进程同步，
     * 不能依赖已废弃且不再保证 mtime 重载语义的 MODE_MULTI_PROCESS。
     */
    private val PREFS_MODE = Context.MODE_PRIVATE

    fun prefs(ctx: Context): SharedPreferences = ctx.getSharedPreferences(FILE, PREFS_MODE)
    fun prefs(ctx: Context, name: String): SharedPreferences = ctx.getSharedPreferences(name, PREFS_MODE)
    private const val KEY_HEIGHT = "kb_height_scale"
    private const val KEY_CAND_MAX = "cand_max"
    private const val KEY_PREVIEW = "key_preview"
    private const val KEY_PRESS_ANIMATION = "key_press_animation"
    private const val KEY_SWIPE_SYMBOLS = "key_swipe_symbols"
    private const val KEY_BG_OPACITY = "bg_opacity"
    private const val KEY_BLUR_PX = "blur_strength_px"
    private const val KEY_BLUR_DP_LEGACY = "blur_strength_dp"
    private const val KEY_CORNERS = "kb_corners"
    private const val KEY_PREDICTION = "prediction_enabled"
    private const val KEY_LEARNING = "learning_enabled"
    private const val KEY_FUZZY = "fuzzy_pinyin_enabled"
    private const val KEY_AUTOCORRECT = "autocorrect_enabled"
    private const val KEY_SPACE_CONVERT = "space_convert_enabled"
    private const val KEY_SMART_PUNCTUATION = "smart_punctuation_enabled"
    private const val KEY_DOUBLE_SPACE_PERIOD = "double_space_period_enabled"
    private const val KEY_PAIRED_PUNCTUATION = "paired_punctuation_enabled"
    private const val KEY_NEURAL_RERANK = "neural_rerank_enabled"
    private const val KEY_PHONO = "phono_assist_enabled"
    private const val KEY_EMAIL_SUFFIX = "email_suffix_enabled"
    private const val KEY_ARITHMETIC_RESULT = "arithmetic_result_enabled"
    private const val KEY_QUICK_DELETE = "backspace_quick_delete_enabled"
    private const val KEY_CLIPBOARD_HISTORY = "clipboard_history_enabled"
    private const val KEY_CORNER_QUOTES = "corner_quotes_enabled"
    private const val KEY_DIAG_TOAST = "diag_toast"
    private const val KEY_DIAG_TOAST_COUNT = "diag_toast_count"
    private const val KEY_FAIL_TOAST_COUNT = "fail_toast_count"
    private const val KEY_TOASTED_VERSION = "toasted_version_code"

    /** 液态玻璃面板不透明度：0（更通透）~ 100（更实），默认 50 呈现高透明 Liquid Glass */
    fun bgOpacity(ctx: Context): Int =
        prefs(ctx).getInt(KEY_BG_OPACITY, 50).coerceIn(0, 100)

    fun setBgOpacity(ctx: Context, v: Int) {
        prefs(ctx).edit().putInt(KEY_BG_OPACITY, v.coerceIn(0, 100)).apply()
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
            .apply()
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

    /** 候选字号固定 19.0sp（产品决策，设置页不提供调节）；保留统一读取入口，忽略旧版遗留的 cand_font_sp 值。 */
    fun candFontSp(@Suppress("UNUSED_PARAMETER") ctx: Context): Float = PreferenceRules.CAND_FONT_DEFAULT

    /** 上屏后是否显示下一词联想（默认开；关闭后不再请求/展示联想候选） */
    fun predictionEnabled(ctx: Context): Boolean =
        prefs(ctx).getBoolean(KEY_PREDICTION, true)

    fun setPredictionEnabled(ctx: Context, v: Boolean) {
        prefs(ctx).edit().putBoolean(KEY_PREDICTION, v).apply()
    }

    /** 剪贴板历史采集开关：默认关闭；用户显式开启后才在输入视图可见且非敏感输入框时采集。 */
    fun clipboardHistoryEnabled(ctx: Context): Boolean =
        prefs(ctx).getBoolean(KEY_CLIPBOARD_HISTORY, false)

    fun setClipboardHistoryEnabled(ctx: Context, v: Boolean) {
        prefs(ctx).edit().putBoolean(KEY_CLIPBOARD_HISTORY, v).apply()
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

    /** 是否启用 PhonoP2C 备选整句候选（实验，仅 arm64-v8a；默认开启，缺失资产/加载失败时静默回退） */
    fun phonoAssistEnabled(ctx: Context): Boolean =
        prefs(ctx).getBoolean(KEY_PHONO, true)

    fun setPhonoAssistEnabled(ctx: Context, v: Boolean) {
        prefs(ctx).edit().putBoolean(KEY_PHONO, v).apply()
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

    /** 按键按下即时高亮 + 短涟漪动画（v0.9.233 默认开启；关闭后仍保留静态按压高亮） */
    fun keyPressAnimation(ctx: Context): Boolean =
        prefs(ctx).getBoolean(KEY_PRESS_ANIMATION, true)

    fun setKeyPressAnimation(ctx: Context, v: Boolean) {
        prefs(ctx).edit().putBoolean(KEY_PRESS_ANIMATION, v).apply()
    }

    /** 字母键上滑输入键顶符号/数字（v0.9.233 默认开启；组字中自动禁用避免选词误触） */
    fun swipeSymbols(ctx: Context): Boolean =
        prefs(ctx).getBoolean(KEY_SWIPE_SYMBOLS, true)

    fun setSwipeSymbols(ctx: Context, v: Boolean) {
        prefs(ctx).edit().putBoolean(KEY_SWIPE_SYMBOLS, v).apply()
    }

    /** 模糊音开关（zh/z、ch/c、sh/s、r/l、an/ang、en/eng、in/ing、ian/iang、uan/uang、un/ong；v0.9.228 取消 n/l，v0.9.229 取消 f/h），默认全开并覆盖全拼/简拼/混合简拼 */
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

    /**
     * 中文标点后按空格转英文标点（学习水杉 0.11.0 的「空格转换」），默认关闭。
     * 打开后 `，`+空格 → `, `、`。`+空格 → `. `；括号/引号只转 ASCII 不补空格。
     */
    fun spaceConvertEnabled(ctx: Context): Boolean =
        prefs(ctx).getBoolean(KEY_SPACE_CONVERT, false)

    fun setSpaceConvertEnabled(ctx: Context, v: Boolean) {
        prefs(ctx).edit().putBoolean(KEY_SPACE_CONVERT, v).apply()
    }

    /**
     * 智能标点上下文（学习水杉 0.11.0，默认开启）：
     * 中文模式空闲时，ASCII 数字或字母后输入 `,` `.` `:` 保持半角（`3.14`、`12:30`、`v1.2`）。
     */
    fun smartPunctuationEnabled(ctx: Context): Boolean =
        prefs(ctx).getBoolean(KEY_SMART_PUNCTUATION, true)

    fun setSmartPunctuationEnabled(ctx: Context, v: Boolean) {
        prefs(ctx).edit().putBoolean(KEY_SMART_PUNCTUATION, v).apply()
    }

    /** 中文空闲时双击空格补句号（默认关闭，500 ms 内且前文非空白）。 */
    fun doubleSpacePeriodEnabled(ctx: Context): Boolean =
        prefs(ctx).getBoolean(KEY_DOUBLE_SPACE_PERIOD, false)

    fun setDoubleSpacePeriodEnabled(ctx: Context, v: Boolean) {
        prefs(ctx).edit().putBoolean(KEY_DOUBLE_SPACE_PERIOD, v).apply()
    }

    /** 成对标点自动补全 + 跨过（默认关闭灰度，涉及编辑器光标兼容性）。 */
    fun pairedPunctuationEnabled(ctx: Context): Boolean =
        prefs(ctx).getBoolean(KEY_PAIRED_PUNCTUATION, false)

    fun setPairedPunctuationEnabled(ctx: Context, v: Boolean) {
        prefs(ctx).edit().putBoolean(KEY_PAIRED_PUNCTUATION, v).apply()
    }

    /** 本地助手：光标在邮箱地址里的 `@` 后显示常驻邮箱后缀候选，默认开启（离线，只读光标前 ≤64 字符）。 */
    fun emailSuffixEnabled(ctx: Context): Boolean =
        prefs(ctx).getBoolean(KEY_EMAIL_SUFFIX, true)

    fun setEmailSuffixEnabled(ctx: Context, v: Boolean) {
        prefs(ctx).edit().putBoolean(KEY_EMAIL_SUFFIX, v).apply()
    }

    /** 本地助手：光标前完整四则算式在候选栏显示 `=结果`，点按上屏，默认开启（离线，密码框不触发）。 */
    fun arithmeticResultEnabled(ctx: Context): Boolean =
        prefs(ctx).getBoolean(KEY_ARITHMETIC_RESULT, true)

    fun setArithmeticResultEnabled(ctx: Context, v: Boolean) {
        prefs(ctx).edit().putBoolean(KEY_ARITHMETIC_RESULT, v).apply()
    }

    /** 退格按住上滑快速删除光标前文本，默认开启。 */
    fun quickDeleteEnabled(ctx: Context): Boolean =
        prefs(ctx).getBoolean(KEY_QUICK_DELETE, true)

    fun setQuickDeleteEnabled(ctx: Context, v: Boolean) {
        prefs(ctx).edit().putBoolean(KEY_QUICK_DELETE, v).apply()
    }

    /** 中文符号页引号键输出直角引号『』「」（默认关闭，仍输出“”‘’）。 */
    fun cornerQuotesEnabled(ctx: Context): Boolean =
        prefs(ctx).getBoolean(KEY_CORNER_QUOTES, false)

    fun setCornerQuotesEnabled(ctx: Context, v: Boolean) {
        prefs(ctx).edit().putBoolean(KEY_CORNER_QUOTES, v).apply()
    }
}
