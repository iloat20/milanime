package com.milanime

import android.content.Context
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

/**
 * 安全键盘：不依赖自定义 Canvas、不依赖皮肤线程。
 *
 * 用途：当完整的原生自绘键盘（NativeInputView）在本机测量/初始化异常时，仍能弹出一个可打字的最小键盘，
 * 并在顶部状态条上直接显示诊断信息（引擎是否就绪、最近一次启动阶段、最近异常摘要）。
 *
 * 交互仍然复用 ImeService 的既有回调（onKey / onSelect / onSettingsClick / onClipboardClick / onHideClick），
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

    private val statusRow = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setBackgroundColor(0xFF101010.toInt())
        addView(statusBar, LinearLayout.LayoutParams(0, dp(20f), 1f))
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
    private var displayedPreeditText: String = ""
    private var actionLabel: String = "完成"
    private var chineseMode: Boolean = true
    private var shifted: Boolean = false
    private var page: Int = KeyboardUi.PAGE_LETTERS
    private var maxVisible: Int = 8

    /** 底层内容列：诊断条 + 候选栏 + 键位 */
    private val contentCol = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }

    /** 覆盖层宿主：盖住键位区域（诊断条 + 候选栏以下），默认 GONE，不改变窗口总高 */
    private val overlayHost = FrameLayout(context).apply { visibility = View.GONE }

    private val root = FrameLayout(context).apply {
        setBackgroundColor(0xFF0A0A0A.toInt())
    }

    init {
        setBackgroundColor(0xFF0A0A0A.toInt())
        contentCol.addView(statusRow, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(22f)))
        contentCol.addView(candidateBar, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(38f)))
        // 同样不能用 height=0 + weight=1：WRAP_CONTENT(AT_MOST) 父容器下权重子 View 会被量成 0 高。
        // 改 WRAP_CONTENT，让内部行按固定行高自然撑开。
        contentCol.addView(keyArea, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        root.addView(contentCol, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        // 覆盖层顶边对齐键位区起点（诊断条 22dp + 候选栏 38dp），填满剩余键区段
        val overlayLp = FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        overlayLp.topMargin = dp(22f + 38f)
        root.addView(overlayHost, overlayLp)
        addView(root, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        refreshStatus()
        buildKeys()
    }

    /** 防御性测量保底：父容器不给 EXACTLY 高度时，面板至少保留状态栏 + 候选栏 + 两行键高。 */
    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
        val floor = ((22f + 38f + 40f * 2f) * density).toInt().coerceAtLeast(1)
        if (measuredHeight < floor) {
            setMeasuredDimension(measuredWidth, resolveSize(floor, heightMeasureSpec))
            // v0.9.286：与 NativeInputView 一致，等待布局稳定后再判断零高，避免过渡态误写诊断条
            scheduleKeyAreaProbe()
        } else {
            cancelKeyAreaProbe()
            if (keyAreaDiagShown) post { hideKeyAreaDiagnosticIfNeeded() }
        }
    }

    private var keyAreaDiagShown = false
    private var keyAreaProbe: Runnable? = null
    private var keyAreaProbeCount = 0

    private fun scheduleKeyAreaProbe() {
        if (keyAreaDiagShown || keyAreaProbe != null) return
        keyAreaProbeCount = 0
        val probe = object : Runnable {
            override fun run() {
                keyAreaProbe = null
                if (!isAttachedToWindow) return
                val action = KeyboardHeightDiagnosticPolicy.decide(
                    keyboardVisible = keyArea.visibility == VISIBLE,
                    panelHeightPx = height,
                    keyboardHeightPx = keyArea.height,
                    probesDone = keyAreaProbeCount,
                )
                when (action) {
                    KeyboardHeightDiagnosticPolicy.Action.HEALTHY -> hideKeyAreaDiagnosticIfNeeded()
                    KeyboardHeightDiagnosticPolicy.Action.WAIT -> {
                        keyAreaProbeCount++
                        keyAreaProbe = this
                        postDelayed(this, KeyboardHeightDiagnosticPolicy.PROBE_INTERVAL_MS)
                    }
                    KeyboardHeightDiagnosticPolicy.Action.REPORT -> {
                        keyAreaDiagShown = true
                        statusBar.text = KEY_AREA_DIAG_TEXT
                    }
                    KeyboardHeightDiagnosticPolicy.Action.GIVE_UP -> Unit
                }
            }
        }
        keyAreaProbe = probe
        postDelayed(probe, KeyboardHeightDiagnosticPolicy.PROBE_INTERVAL_MS)
    }

    private fun cancelKeyAreaProbe() {
        keyAreaProbe?.let { removeCallbacks(it) }
        keyAreaProbe = null
    }

    private fun hideKeyAreaDiagnosticIfNeeded() {
        if (keyAreaDiagShown) {
            keyAreaDiagShown = false
            if (statusBar.text == KEY_AREA_DIAG_TEXT) refreshStatus()
        }
    }

    override fun onDetachedFromWindow() {
        cancelKeyAreaProbe()
        super.onDetachedFromWindow()
    }

    private companion object {
        const val KEY_AREA_DIAG_TEXT = "诊断：键盘区域测量为 0 高"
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
        val mode = "安全兜底模式"
        val stage = runCatching { CrashJournal.stageLine(context) }.getOrDefault("")
        statusBar.text = context.getString(R.string.safe_mode_status, appVersion(), mode, engine, stage)
    }

    // ---------------- 候选栏 ----------------

    override fun displayedPreedit(): String = displayedPreeditText

    override fun setState(preedit: String, candidates: List<String>, prediction: Boolean, hint: String) {
        displayedPreeditText = preedit
        refreshStatus(force = false)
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
            }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.MATCH_PARENT))
        }
        candidateRow.addView(toolLabel("⚙") { onSettingsClick?.invoke() })
        candidateRow.addView(toolLabel("📋") { onClipboardClick?.invoke() })
        candidateRow.addView(toolLabel("⌄") { onHideClick?.invoke() })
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
                "qwertyuiop".map { it.toString().let { s -> val v = if (shifted) s.uppercase() else s; v to v } },
                "asdfghjkl".map { it.toString().let { s -> val v = if (shifted) s.uppercase() else s; v to v } },
                listOf("⇧" to KeyboardUi.KEY_SHIFT) +
                    "zxcvbnm".map { it.toString().let { s -> val v = if (shifted) s.uppercase() else s; v to v } } +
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
                ViewGroup.LayoutParams.MATCH_PARENT, dp(44f)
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
                            buildKeys()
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
                        // 安全键盘的 Shift 为一次性大写：字母上屏后立即回到小写，与主键盘行为一致
                        if (shifted && value.length == 1 && value[0] in 'A'..'Z') {
                            shifted = false
                            buildKeys()
                        }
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
    override fun setKeyboardHiddenForClipboard(hidden: Boolean) {
        // 键位始终留在布局里占位，窗口不塌高；剪贴板作为不透明覆盖层盖在键区上方
        overlayHost.visibility = if (hidden && overlayHost.childCount > 0) View.VISIBLE else View.GONE
    }
    override fun attachOverlay(v: View) {
        overlayHost.removeAllViews()
        (v.parent as? ViewGroup)?.removeView(v)
        val wrapper = ScrollView(context).apply {
            addView(v, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        overlayHost.addView(wrapper, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        overlayHost.visibility = View.VISIBLE
    }
    override fun detachOverlay() {
        overlayHost.removeAllViews()
        overlayHost.visibility = View.GONE
    }
    override fun beginInlineSuggestions() = Unit
    override fun addInlineSuggestionView(v: View) = Unit
    override fun clearInlineSuggestions() = Unit
}

