package com.example.miniime

import android.content.Context
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

/**
 * 安全键盘：不依赖 Compose、不依赖自定义 Canvas、不依赖皮肤线程。
 *
 * 用途：当完整外观（Compose 表面）在本机无法正常显示时，仍能弹出一个可打字的最小键盘，
 * 并在顶部状态条上直接显示诊断信息（引擎是否就绪、最近一次启动阶段、最近异常摘要）。
 *
 * 交互仍然复用 ImeService 的既有回调（onKey / onSelect / onToolbar），
 * 所以分词、候选、学习、联想的行为与完整键盘完全一致，只是外观简单。
 */
class SafeInputView(context: Context) : ImeInputView(context) {

    private val density = resources.displayMetrics.density
    private fun dp(v: Float) = (v * density + 0.5f).toInt()

    private val statusBar = TextView(context).apply {
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
        setTextColor(0xFF7FD1A0.toInt())
        setSingleLine(true)
        setPadding(dp(10f), dp(3f), dp(4f), dp(3f))
    }

    private val fullModeBtn = TextView(context).apply {
        text = "试完整外观"
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
        setTextColor(0xFFFFD48A.toInt())
        gravity = Gravity.CENTER
        setPadding(dp(8f), dp(2f), dp(8f), dp(2f))
        setOnClickListener {
            Prefs.setFullKeyboardEnabled(context, true)
            android.widget.Toast.makeText(
                context,
                "已切换：请收起键盘，再点一下输入框就会尝试完整外观（失败会自动回到安全键盘）",
                android.widget.Toast.LENGTH_LONG
            ).show()
            refreshStatus()
        }
    }

    private val statusRow = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setBackgroundColor(0xFF101010.toInt())
        addView(statusBar, LinearLayout.LayoutParams(0, dp(20f), 1f))
        addView(fullModeBtn, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(20f)))
    }

    private val preeditView = TextView(context).apply {
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
        setTextColor(0xFFB8B8B8.toInt())
        setSingleLine(true)
        setPadding(dp(10f), 0, 0, 0)
    }

    private val candidateRow = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
    }

    private val candidateScroll = HorizontalScrollView(context).apply {
        isHorizontalScrollBarEnabled = false
        isFillViewport = true
        addView(candidateRow, ViewGroup.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.MATCH_PARENT))
    }

    private val candidateBar = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setBackgroundColor(0xFF151515.toInt())
        addView(preeditView, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.MATCH_PARENT))
        addView(candidateScroll, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f))
    }

    private val keyArea = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(5f), dp(5f), dp(5f), dp(6f))
        setBackgroundColor(0xFF0A0A0A.toInt())
    }

    private var candidates: List<String> = emptyList()
    private var preedit: String = ""
    private var actionLabel: String = "完成"
    private var chineseMode: Boolean = true
    private var shifted: Boolean = false
    private var page: Int = KeyboardUi.PAGE_LETTERS
    private var maxVisible: Int = 8

    private val root = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        setBackgroundColor(0xFF0A0A0A.toInt())
    }

    init {
        setBackgroundColor(0xFF0A0A0A.toInt())
        root.addView(statusRow, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(22f)))
        root.addView(candidateBar, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(38f)))
        root.addView(keyArea, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        addView(root, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        refreshStatus()
        buildKeys()
    }

    // ---------------- 诊断状态条 ----------------

    /** 由 ImeService 在引擎状态变化时调用，让用户直接在键盘上看到初始化结果。 */
    fun setStatus(text: String) {
        statusBar.text = text
    }

    private var lastStatusAt = 0L

    private fun refreshStatus(force: Boolean = true) {
        val now = android.os.SystemClock.elapsedRealtime()
        if (!force && now - lastStatusAt < 1500L) return
        lastStatusAt = now
        val engine = if (NativeBridge.isLoaded) "native已载" else "native未载"
        val mode = if (Prefs.fullKeyboardEnabled(context)) "下次启用完整外观" else "安全模式"
        val stage = runCatching { CrashJournal.stageLine(context) }.getOrDefault("")
        statusBar.text = "MiniIME v${appVersion()} · $mode · $engine · $stage"
        fullModeBtn.visibility = if (Prefs.fullKeyboardEnabled(context)) View.GONE else View.VISIBLE
    }

    // ---------------- 候选栏 ----------------

    override fun setState(preedit: String, candidates: List<String>, prediction: Boolean) {
        refreshStatus(force = false)
        this.preedit = preedit
        this.candidates = candidates.take(CandidateUi.MAX_CANDIDATES)
        val shown = preeditView
        shown.text = if (preedit.isEmpty()) "" else preedit
        shown.visibility = if (preedit.isEmpty()) View.GONE else View.VISIBLE
        rebuildCandidates()
    }

    override fun setMaxVisible(n: Int) {
        maxVisible = PreferenceRules.normalizeCandMax(n)
        rebuildCandidates()
    }

    override fun candidateAt(index: Int): String? = candidates.getOrNull(index)

    override fun setExpanded(expanded: Boolean) = Unit

    override fun cancelPendingInput() = Unit

    private fun rebuildCandidates() {
        candidateRow.removeAllViews()
        val limit = maxVisible.coerceIn(4, 8)
        candidates.take(limit).forEachIndexed { index, word ->
            candidateRow.addView(TextView(context).apply {
                text = word
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
                setTextColor(if (index == 0) 0xFF7FB4FF.toInt() else 0xFFEDEDED.toInt())
                setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL))
                gravity = Gravity.CENTER
                setPadding(dp(11f), 0, dp(11f), 0)
                setOnClickListener { onSelectListener?.invoke(index) }
                setOnLongClickListener {
                    onCandidateLongPressListener?.invoke(index)
                    true
                }
            }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.MATCH_PARENT))
        }
        candidateRow.addView(toolLabel("⚙") { onToolbarListener?.invoke(CandidateUi.TOOL_SETTINGS) })
        candidateRow.addView(toolLabel("⌄") { onToolbarListener?.invoke(CandidateUi.TOOL_HIDE) })
    }

    /** 从系统包信息读版本号，不依赖 BuildConfig（避免构建变体/裁剪差异）。 */
    private fun appVersion(): String = try {
        @Suppress("DEPRECATION")
        context.packageManager.getPackageInfo(context.packageName, 0).versionName ?: "?"
    } catch (_: Throwable) {
        "?"
    }

    private fun toolLabel(label: String, onClick: () -> Unit): TextView = TextView(context).apply {
        text = label
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
        setTextColor(0xFFB9C6D8.toInt())
        gravity = Gravity.CENTER
        setPadding(dp(10f), 0, dp(10f), 0)
        setOnClickListener { onClick() }
    }

    // ---------------- 键位 ----------------

    override fun setChineseMode(chinese: Boolean) {
        chineseMode = chinese
        buildKeys()
    }

    override fun setActionLabel(label: String) {
        actionLabel = label
        buildKeys()
    }

    override fun setPage(p: Int) {
        page = p
        shifted = false
        buildKeys()
    }

    override fun currentPage(): Int = page

    override fun setAutoCaps(on: Boolean) = Unit

    private fun buildKeys() {
        keyArea.removeAllViews()
        val rows: List<List<Pair<String, String>>> = when (page) {
            KeyboardUi.PAGE_NUM -> listOf(
                listOf("1" to "1", "2" to "2", "3" to "3"),
                listOf("4" to "4", "5" to "5", "6" to "6"),
                listOf("7" to "7", "8" to "8", "9" to "9"),
                listOf("ABC" to KeyboardUi.KEY_LETTERS, "0" to "0", "⌫" to KeyboardUi.KEY_BACKSPACE)
            )
            KeyboardUi.PAGE_SYMBOL -> listOf(
                listOf("，" to "，", "。" to "。", "？" to "？", "！" to "！", "、" to "、"),
                listOf("：“" to "：", "；" to "；", "（" to "（", "）" to "）", "@" to "@"),
                listOf("#" to "#", "%" to "%", "&" to "&", "-" to "-", "…" to "…"),
                listOf("ABC" to KeyboardUi.KEY_LETTERS, "空格" to KeyboardUi.KEY_SPACE, "⌫" to KeyboardUi.KEY_BACKSPACE)
            )
            else -> listOf(
                "qwertyuiop".map { it.toString().let { s -> if (shifted) s.uppercase() to s else s to s } },
                "asdfghjkl".map { it.toString().let { s -> if (shifted) s.uppercase() to s else s to s } },
                listOf("⇧" to KeyboardUi.KEY_SHIFT) +
                    "zxcvbnm".map { it.toString().let { s -> if (shifted) s.uppercase() to s else s to s } } +
                    listOf("⌫" to KeyboardUi.KEY_BACKSPACE),
                listOf(
                    "123" to KeyboardUi.KEY_SYM,
                    "，" to ",",
                    "空格" to KeyboardUi.KEY_SPACE,
                    (if (chineseMode) "拼/英" else "英/拼") to KeyboardUi.KEY_LANG,
                    actionLabel to KeyboardUi.KEY_ACTION
                )
            )
        }
        for (row in rows) {
            val rowView = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            keyArea.addView(rowView, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f
            ).apply { bottomMargin = dp(4f) })
            for ((label, value) in row) {
                val wide = value == KeyboardUi.KEY_SPACE
                val btn = TextView(context).apply {
                    text = label
                    gravity = Gravity.CENTER
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, if (label.length > 2) 13f else 17f)
                    setTextColor(0xFFF2F2F2.toInt())
                    setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL))
                    background = GradientDrawable().apply {
                        cornerRadius = dp(6f).toFloat()
                        setColor(0xFF2C2C2C.toInt())
                    }
                    isClickable = true
                    setOnClickListener {
                        if (value == KeyboardUi.KEY_SHIFT) {
                            shifted = !shifted
                            onKeyListener?.invoke(KeyboardUi.KEY_SHIFT)
                            return@setOnClickListener
                        }
                        if (value == KeyboardUi.KEY_SYM || value == KeyboardUi.KEY_LETTERS || value == KeyboardUi.KEY_NUM) {
                            page = when (value) {
                                KeyboardUi.KEY_SYM -> KeyboardUi.PAGE_SYMBOL
                                KeyboardUi.KEY_NUM -> KeyboardUi.PAGE_NUM
                                else -> KeyboardUi.PAGE_LETTERS
                            }
                            buildKeys()
                            return@setOnClickListener
                        }
                        onKeyListener?.invoke(value)
                    }
                    setOnLongClickListener {
                        onLongPressListener?.invoke()
                        true
                    }
                }
                val lp = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, if (wide) 3.4f else 1f)
                lp.marginStart = if (rowView.childCount == 0) 0 else dp(4f)
                rowView.addView(btn, lp)
            }
        }
    }

    // ---------------- 其余契约（安全键盘不做） ----------------

    override fun setGlassMode(on: Boolean) = Unit
    override fun setGlassOpacity(opacityPercent: Int) = Unit
    override fun setBackdropBlur(radiusPx: Float) = Unit
    override fun setPanelBg(color: Int) = Unit
    override fun setCandTextSize(sp: Float) = Unit
    override fun setWindowVisible(visible: Boolean) = Unit
    override fun setActionEnabled(enabled: Boolean) = Unit
    override fun setKeyboardHiddenForClipboard(hidden: Boolean) = Unit
    override fun attachOverlay(v: View) {
        val wrapper = ScrollView(context).apply { addView(v) }
        root.addView(wrapper, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 3f))
    }
    override fun beginInlineSuggestions() = Unit
    override fun addInlineSuggestionView(v: View) = Unit
    override fun clearInlineSuggestions() = Unit
}

