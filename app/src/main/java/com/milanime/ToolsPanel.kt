package com.milanime

import android.content.Context
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * 本地工具面板（v0.9.232）：覆盖在键盘区上的离线工具层，分「本地工具」与「文本编辑」两页。
 *
 * - 本地工具：日期/时间/星期快捷上屏（纯 Kotlin，设备本地时区）+ 拆字反查（引擎内编入的部件表，
 *   `huohuohuo`→焱、`nvzi`→好）；只读面板输入框，不联网、不读编辑器内容、不落盘。
 * - 文本编辑：4×4 按键，只通过 InputConnection 发方向/选区/剪切复制粘贴动作；密码框由 ImeService 禁复制剪切。
 *
 * 所有控件使用输入法 Service 的 Context 程序化构建，不依赖 Activity/PopupWindow，避免输入法窗口 token 问题。
 */
class ToolsPanel(context: Context) : FrameLayout(context) {
    var onClose: (() -> Unit)? = null
    var onCommitText: ((String) -> Unit)? = null
    var onEditAction: ((String) -> Unit)? = null
    var queryChaizi: ((String) -> Array<String>)? = null

    private val density = resources.displayMetrics.density
    private val mainHandler = Handler(Looper.getMainLooper())
    private var worker: ExecutorService? = null
    private val medium = Typeface.create("sans-serif-medium", Typeface.NORMAL)

    private var dark: Boolean = true
    private var page = PAGE_TOOLS
    private var querySeq = 0
    private val resultRows = ArrayList<TextView>()

    private val rootCol = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
    private val header = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
    private val titleView = TextView(context)
    private val tabTools = TextView(context)
    private val tabEdit = TextView(context)
    private val body = FrameLayout(context)

    private val toolsScroll = ScrollView(context)
    private val editScroll = ScrollView(context)
    private val toolsView = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
    private val editView = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }

    private val chaiziCodeView = TextView(context)
    private var chaiziCode = ""
    private val chaiziStatus = TextView(context)
    private val letterButtons = ArrayList<TextView>()
    private val chaiziResults = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }

    init {
        setBackgroundColor(0xFF1B1B1F.toInt())
        isClickable = true
        rootCol.setPadding(dp(14f), 0, dp(14f), dp(10f))
        addView(rootCol, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))

        // 页头：返回 + 标题 + 两个页签
        val back = TextView(context).apply {
            text = "‹ 返回"
            textSize = 15f
            gravity = Gravity.CENTER
            setPadding(dp(8f), dp(10f), dp(8f), dp(10f))
            contentDescription = "返回键盘"
            setOnClickListener { onClose?.invoke() }
        }
        header.addView(back, LinearLayout.LayoutParams(dp(72f), dp(48f)))
        titleView.apply {
            text = "本地工具"
            textSize = 16f
            setTypeface(medium, Typeface.NORMAL)
            gravity = Gravity.CENTER_VERTICAL
        }
        header.addView(titleView, LinearLayout.LayoutParams(0, dp(48f), 1f))
        tabTools.apply {
            text = "本地工具"
            textSize = 12.5f
            gravity = Gravity.CENTER
            setPadding(dp(10f), dp(6f), dp(10f), dp(6f))
            setOnClickListener { switchPage(PAGE_TOOLS) }
        }
        tabEdit.apply {
            text = "文本编辑"
            textSize = 12.5f
            gravity = Gravity.CENTER
            setPadding(dp(10f), dp(6f), dp(10f), dp(6f))
            setOnClickListener { switchPage(PAGE_EDIT) }
        }
        header.addView(tabTools, LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, dp(36f)).apply { marginEnd = dp(6f) })
        header.addView(tabEdit, LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, dp(36f)))
        rootCol.addView(header, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, dp(48f)))

        buildToolsPage()
        buildEditPage()
        toolsScroll.isVerticalScrollBarEnabled = false
        toolsScroll.clipToPadding = false
        toolsScroll.addView(toolsView, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        body.addView(toolsScroll, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        editScroll.isVerticalScrollBarEnabled = false
        editScroll.clipToPadding = false
        editScroll.addView(editView, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        body.addView(editScroll, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        rootCol.addView(body, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, 0, 1f))
        applyPalette()
        switchPage(PAGE_TOOLS)
    }

    private fun dp(v: Float): Int = (v * density + 0.5f).toInt()

    private fun rounded(color: Int, radiusDp: Float, stroke: Int = 0): GradientDrawable =
        GradientDrawable().apply {
            cornerRadius = dp(radiusDp).toFloat()
            setColor(color)
            if (stroke != 0) setStroke(dp(1f), stroke)
        }

    private fun applyPalette() {
        val bg = if (dark) 0xFF1B1B1F.toInt() else 0xFFF7F7F5.toInt()
        val primary = if (dark) 0xFFF3F5F8.toInt() else 0xFF1B1B20.toInt()
        val secondary = if (dark) 0xA6FFFFFF.toInt() else 0xFF6E6E78.toInt()
        val card = if (dark) 0x2BFFFFFF else 0xFFFFFFFF.toInt()
        val stroke = if (dark) 0x30FFFFFF else 0x14000000
        val accent = if (dark) 0xFF8FB6F0.toInt() else 0xFF3D6FD6.toInt()
        setBackgroundColor(bg)
        titleView.setTextColor(primary)
        (header.getChildAt(0) as? TextView)?.setTextColor(primary)
        tabTools.setTextColor(if (page == PAGE_TOOLS) accent else secondary)
        tabEdit.setTextColor(if (page == PAGE_EDIT) accent else secondary)
        tabTools.background = if (page == PAGE_TOOLS) rounded(if (dark) 0x268FB6F0 else 0x1A3D6FD6, 10f) else null
        tabEdit.background = if (page == PAGE_EDIT) rounded(if (dark) 0x268FB6F0 else 0x1A3D6FD6, 10f) else null
        chaiziCodeView.setTextColor(primary)
        chaiziCodeView.background = rounded(if (dark) 0x1FFFFFFF else 0xFFFFFFFF.toInt(), 12f, stroke)
        chaiziStatus.setTextColor(secondary)
        for (b in letterButtons) {
            val isBack = (b.tag as? String) == "backspace"
            b.setTextColor(if (isBack) secondary else primary)
            b.background = rounded(if (isBack) 0x14FFFFFF else card, 8f, stroke)
        }
        toolsView.setBackgroundColor(0)
        editView.setBackgroundColor(0)
        // 结果按钮、日期按钮与编辑键盘重绘
        for (tv in resultRows) styleResultButton(tv, primary, card, stroke, accent)
        dateContainer?.let { flow ->
            for (i in 0 until flow.childCount) {
                (flow.getChildAt(i) as? TextView)?.let { tv ->
                    tv.setTextColor(primary)
                    tv.background = rounded(if (dark) 0x2BFFFFFF else 0xFFFFFFFF.toInt(), 10f, stroke)
                }
            }
        }
        styleEditButtons(primary, card, stroke, accent)
    }

    private var editButtons: List<TextView> = emptyList()
    private var editLabelColor = 0
    private var editCardColor = 0
    private var editStrokeColor = 0
    private var editAccentColor = 0

    private fun styleResultButton(tv: TextView, primary: Int, card: Int, stroke: Int, accent: Int) {
        tv.setTextColor(primary)
        tv.background = rounded(card, 10f, stroke).apply { setStroke(dp(1f), stroke) }
    }

    private fun styleEditButtons(primary: Int, card: Int, stroke: Int, accent: Int) {
        editLabelColor = primary
        editCardColor = card
        editStrokeColor = stroke
        editAccentColor = accent
        for (b in editButtons) {
            val action = b.tag as? String ?: ""
            val isPrimary = action in setOf("copy", "paste", "select_all")
            b.setTextColor(if (isPrimary) accent else primary)
            b.background = rounded(card, 12f, stroke)
        }
    }

    private fun sectionTitle(text: String): TextView = TextView(context).apply {
        this.text = text
        textSize = 13f
        setTypeface(medium, Typeface.NORMAL)
        setPadding(0, dp(10f), 0, dp(6f))
    }

    // ---- 本地工具页 ----
    private fun buildToolsPage() {
        toolsView.addView(sectionTitle("日期时间（点按上屏）"))
        val dateFlow = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        dateContainer = dateFlow
        for (c in DateCandidatesPolicy.generate(System.currentTimeMillis())) {
            dateFlow.addView(chipButton(c.label, c.text) { text ->
                onCommitText?.invoke(text)
                onClose?.invoke()
            }, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, dp(40f)).apply { bottomMargin = dp(6f) })
        }
        toolsView.addView(dateFlow)

        toolsView.addView(sectionTitle("拆字反查（点字母输入部件拼音）"))
        chaiziCodeView.apply {
            text = "输入部件拼音，如 nvzi → 好、huohuohuo → 焱"
            textSize = 15f
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12f), 0, dp(12f), 0)
            minHeight = dp(40f)
        }
        toolsView.addView(chaiziCodeView, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, dp(40f)))
        // IME 面板覆盖住键盘，不能依赖系统软键盘：内置 26 字母小键盘，离线直接点按
        val rows = listOf("abcdefghi", "jklmnopqr", "stuvwxyz")
        for ((ri, letters) in rows.withIndex()) {
            val row = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
            for ((ci, ch) in letters.withIndex()) {
                val b = TextView(context).apply {
                    text = ch.toString()
                    textSize = 15f
                    gravity = Gravity.CENTER
                    contentDescription = "拆字输入字母 $ch"
                    setOnClickListener { appendChaiziChar(ch) }
                }
                row.addView(b, LinearLayout.LayoutParams(0, dp(34f), 1f).apply {
                    marginEnd = if (ci < letters.length - 1) dp(3f) else 0
                    bottomMargin = dp(3f)
                })
                letterButtons.add(b)
            }
            if (ri == 2) {
                val back = TextView(context).apply {
                    text = "⌫"
                    textSize = 16f
                    gravity = Gravity.CENTER
                    tag = "backspace"
                    contentDescription = "删除拆字输入最后一个字母"
                    setOnClickListener { backspaceChaizi() }
                }
                row.addView(back, LinearLayout.LayoutParams(0, dp(34f), 1f).apply { bottomMargin = dp(3f) })
                letterButtons.add(back)
            } else {
                row.addView(View(context), LinearLayout.LayoutParams(0, 1, 1f))
            }
            toolsView.addView(row)
        }
        chaiziStatus.apply {
            text = "点字母组成部件拼音；只查本机编入的拆字表，不联网、不写盘"
            textSize = 11.5f
            setPadding(dp(2f), dp(6f), 0, dp(6f))
        }
        toolsView.addView(chaiziStatus)
        toolsView.addView(chaiziResults)
        resultRows.clear()
        toolsView.addView(TextView(context).apply {
            text = "提示：也可在拼音键盘里直接打全拼；本面板只补充离线小工具，不改变全拼引擎。"
            textSize = 11.5f
            alpha = 0.72f
            setPadding(0, dp(8f), 0, dp(8f))
        })
    }

    private fun chipButton(label: String, value: String, onClick: (String) -> Unit): TextView =
        TextView(context).apply {
            text = "$label  ·  $value"
            textSize = 14f
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12f), 0, dp(12f), 0)
            contentDescription = "$label：$value，点按上屏"
            setOnClickListener { onClick(value) }
            tag = "chip"
        }

    private fun appendChaiziChar(ch: Char) {
        if (chaiziCode.length >= 24) return
        chaiziCode += ch
        chaiziCodeView.text = chaiziCode
        scheduleChaizi(chaiziCode)
    }

    private fun backspaceChaizi() {
        if (chaiziCode.isNotEmpty()) {
            chaiziCode = chaiziCode.dropLast(1)
            chaiziCodeView.text = if (chaiziCode.isEmpty()) "输入部件拼音，如 nvzi → 好、huohuohuo → 焱" else chaiziCode
            scheduleChaizi(chaiziCode)
        }
    }

    private fun scheduleChaizi(raw: String) {
        val code = raw.trim().lowercase()
        val seq = ++querySeq
        if (code.length < 2 || code.any { it !in 'a'..'z' }) {
            renderChaizi(emptyList(), code)
            return
        }
        chaiziStatus.text = "查询中…"
        queryExecutor().execute {
            val rows = try {
                if (NativeBridge.isLoaded) NativeBridge.queryChaizi(code) else emptyArray()
            } catch (_: Throwable) {
                emptyArray()
            }
            mainHandler.post { if (seq == querySeq && !isDetachedFromWindowSafe()) renderChaizi(rows.toList(), code) }
        }
    }

    /**
     * 面板会随剪贴板/工具切换从 overlayHost 摘挂；detach 时停掉旧线程池，
     * 再挂回时按需重建，避免复用已 shutdown 的 Executor 抛 RejectedExecutionException。
     */
    private fun queryExecutor(): ExecutorService {
        val cur = worker
        if (cur != null && !cur.isShutdown) return cur
        return Executors.newSingleThreadExecutor { r -> Thread(r, "milanime-chaizi") }.also { worker = it }
    }

    private fun isDetachedFromWindowSafe(): Boolean = worker != null && !(worker?.isShutdown ?: true)


    private fun renderChaizi(rows: List<String>, code: String) {
        chaiziResults.removeAllViews()
        resultRows.clear()
        if (code.length < 2) {
            chaiziStatus.text = "点字母组成部件拼音；只查本机编入的拆字表，不联网、不写盘"
            return
        }
        if (rows.isEmpty()) {
            chaiziStatus.text = "没有找到「$code」对应的字"
            return
        }
        chaiziStatus.text = "找到 ${rows.size} 个，点按上屏"
        val c = if (dark) ClipPanelTheme.DARK else ClipPanelTheme.LIGHT
        val rowCount = (rows.size + 1) / 2
        for (i in 0 until rowCount) {
            val row = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
            for (col in 0..1) {
                val idx = i * 2 + col
                if (idx >= rows.size) {
                    row.addView(View(context), LinearLayout.LayoutParams(0, 1, 1f))
                    continue
                }
                val parts = rows[idx].split('\t')
                val word = parts.getOrNull(0).orEmpty()
                val reading = parts.getOrNull(1).orEmpty()
                val tv = TextView(context).apply {
                    text = if (reading.isEmpty()) word else "$word  $reading"
                    textSize = 16f
                    gravity = Gravity.CENTER
                    minHeight = dp(42f)
                    contentDescription = "拆字结果 $word" + (if (reading.isNotEmpty()) "，读音 $reading" else "")
                    setOnClickListener {
                        onCommitText?.invoke(word)
                        onClose?.invoke()
                    }
                }
                styleResultButton(tv, c.textPrimary, c.cardTop, c.cardStroke, c.accent)
                row.addView(tv, LinearLayout.LayoutParams(0, dp(42f), 1f).apply {
                    marginEnd = if (col == 0) dp(6f) else 0
                    bottomMargin = dp(6f)
                })
                resultRows.add(tv)
            }
            chaiziResults.addView(row)
        }
    }

    // ---- 文本编辑页 ----
    private fun buildEditPage() {
        editView.setPadding(0, dp(8f), 0, 0)
        editView.addView(TextView(context).apply {
            text = "文本编辑（4×4）"
            textSize = 13f
            setTypeface(medium, Typeface.NORMAL)
        })
        editView.addView(TextView(context).apply {
            text = "长按可连发方向键；密码输入框禁用全选/复制/剪切。"
            textSize = 11.5f
            alpha = 0.72f
            setPadding(0, dp(4f), 0, dp(8f))
        })
        val defs = listOf(
            "←" to "left", "→" to "right", "↑" to "up", "↓" to "down",
            "选←" to "select_left", "选→" to "select_right", "选↑" to "select_up", "选↓" to "select_down",
            "行首" to "home", "行尾" to "end", "删前" to "backspace", "删后" to "delete",
            "全选" to "select_all", "复制" to "copy", "剪切" to "cut", "粘贴" to "paste",
        )
        val list = ArrayList<TextView>(defs.size)
        for (r in 0 until 4) {
            val row = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
            for (c in 0 until 4) {
                val (label, action) = defs[r * 4 + c]
                val b = TextView(context).apply {
                    text = label
                    textSize = 14f
                    gravity = Gravity.CENTER
                    setTypeface(medium, Typeface.NORMAL)
                    contentDescription = actionLabel(action)
                    tag = action
                    setOnClickListener { onEditAction?.invoke(action) }
                    if (action.startsWith("select") || action in setOf("left", "right", "up", "down", "backspace", "delete")) {
                        setOnLongClickListener { repeatEditAction(action); true }
                    }
                }
                row.addView(b, LinearLayout.LayoutParams(0, dp(44f), 1f).apply {
                    marginEnd = if (c < 3) dp(6f) else 0
                    bottomMargin = dp(6f)
                })
                list.add(b)
            }
            editView.addView(row)
        }
        editButtons = list
    }

    private fun repeatEditAction(action: String) {
        // 3 次连发，足够覆盖方向/删除；长按阻止弹出系统菜单
        var i = 0
        val r = object : Runnable {
            override fun run() {
                onEditAction?.invoke(action)
                i++
                if (i < 3) mainHandler.postDelayed(this, 110L)
            }
        }
        mainHandler.post(r)
    }

    private fun actionLabel(action: String): String = when (action) {
        "left" -> "光标左移"
        "right" -> "光标右移"
        "up" -> "光标上移"
        "down" -> "光标下移"
        "select_left" -> "向左选择"
        "select_right" -> "向右选择"
        "select_up" -> "向上选择"
        "select_down" -> "向下选择"
        "home" -> "移到行首"
        "end" -> "移到行尾"
        "backspace" -> "删除前一个字符"
        "delete" -> "删除后一个字符"
        "select_all" -> "全选"
        "copy" -> "复制"
        "cut" -> "剪切"
        "paste" -> "粘贴"
        else -> action
    }

    fun setDarkMode(darkMode: Boolean) {
        if (dark == darkMode) return
        dark = darkMode
        applyPalette()
        invalidate()
    }

    fun switchPage(next: Int) {
        page = next
        titleView.text = if (next == PAGE_EDIT) "文本编辑" else "本地工具"
        toolsScroll.visibility = if (next == PAGE_TOOLS) VISIBLE else GONE
        editScroll.visibility = if (next == PAGE_EDIT) VISIBLE else GONE
        if (next == PAGE_TOOLS) {
            // 刷新日期，避免面板长时间打开后仍显示旧日期
            rebuildDateChips()
        }
        applyPalette()
        requestLayout()
        invalidate()
    }

    private var dateContainer: LinearLayout? = null

    private fun rebuildDateChips() {
        val flow = dateContainer ?: return
        flow.removeAllViews()
        for (c in DateCandidatesPolicy.generate(System.currentTimeMillis())) {
            val btn = chipButton(c.label, c.text) { text ->
                onCommitText?.invoke(text)
                onClose?.invoke()
            }
            val cpal = if (dark) ClipPanelTheme.DARK else ClipPanelTheme.LIGHT
            btn.setTextColor(cpal.textPrimary)
            btn.background = rounded(cpal.cardTop, 10f, cpal.cardStroke)
            flow.addView(btn, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, dp(40f)).apply { bottomMargin = dp(6f) })
        }
    }

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        worker?.shutdownNow()
        worker = null
        mainHandler.removeCallbacksAndMessages(null)
    }

    /** 每次打开面板刷新日期/时间（避免长时间后台后仍显示旧日期）。 */
    fun onPanelShown() {
        if (page == PAGE_TOOLS) rebuildDateChips()
    }

    companion object {
        const val PAGE_TOOLS = 0
        const val PAGE_EDIT = 1
    }
}
