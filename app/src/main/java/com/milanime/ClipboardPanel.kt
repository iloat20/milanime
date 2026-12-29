package com.milanime

import android.content.Context
import android.content.res.Configuration
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

/**
 * 剪贴板面板（v0.9.86）。
 *
 * 基底自绘不透明面板底（浅色 #F7F7F5 / 深色 #1B1B1F），覆盖整块键盘区，不复用也不透出
 * NativeInputView 的键盘 panelDrawable；深浅色跟随键盘。
 * 内容结构：
 * 第一行：返回箭头 + 居中标题「剪贴板」 + 右侧列表/批量管理图标（无「常用语」分段）；
 * 第二行：居中 `N/99999` 条数计数（管理态右侧出现「清空全部」）；
 * 列表：圆角卡片（浅色白卡 / 深色半透明玻璃卡 + 细描边），2 行截断预览 + 右侧展开箭头，
 *       首屏最多 5 张（槽位高度按可用高度均分），超出上下滑动，底部提示「↓ 还有 N 条，下滑查看」；
 * 交互：点击卡片上屏（管理态点击切换固定），点箭头展开/收起全文，长按弹出操作面板（固定/删除）；
 *       v0.9.232 右上角放大镜进入搜索态，面板内 26 字母小键盘输入关键词实时过滤，无需系统软键盘。
 * 隐私：本类不接触系统剪贴板，仅展示 [refresh] 传入的历史；privateInput 不采集由 ImeService 负责。
 */
class ClipboardPanel(context: Context) : FrameLayout(context) {

    var onPick: ((String) -> Unit)? = null
    var onClose: (() -> Unit)? = null
    var onClear: (() -> Unit)? = null
    var onDelete: ((Int) -> Unit)? = null
    var onPin: ((Int) -> Unit)? = null

    private val density = resources.displayMetrics.density
    private val mediumFont = Typeface.create("sans-serif-medium", Typeface.NORMAL)

    private var dark: Boolean =
        (context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
            Configuration.UI_MODE_NIGHT_YES

    private var manage = false
    private var expandedClip = -1
    private var items: List<ClipEntry> = emptyList()
    /** v0.9.232：搜索态 + 内置小键盘（IME 面板覆盖键盘，不能依赖系统软键盘）；可见项保存原始下标 */
    private var searchActive = false
    private var searchQuery = ""
    private var visible: List<Int> = emptyList()

    private var listHeightPx = 0
    private var lastCardHeightPx = 0

    private val cardTag = Any()
    private val expandedTag = Any()

    // ---- 内容配色（卡片/文字/图标）；面板底色由本类 onDraw 自绘不透明底 ----
    private val colors: ClipPanelTheme.Colors get() = ClipPanelTheme.forDark(dark)
    private val textPrimary: Int get() = colors.textPrimary
    private val textSecondary: Int get() = colors.textSecondary
    private val accent: Int get() = colors.accent
    private val danger: Int get() = colors.danger

    // ---- 顶部第一行 ----
    private val row1 = FrameLayout(context)
    private val backIcon: IconView
    private val listIcon: IconView
    private val titleView = TextView(context)
    private val rightActions = LinearLayout(context)

    // ---- 第二行计数 ----
    private val row2 = FrameLayout(context)
    private val countView = TextView(context)
    private val actionView = TextView(context)

    // ---- v0.9.232 搜索行 + 面板内小键盘 ----
    private val searchRow = FrameLayout(context)
    private val searchDisplay = TextView(context)
    private val miniKeyboard = LinearLayout(context)
    private var searchButton: IconView? = null
    /** 必须在 init 块之前初始化：init 里会调用 rebuildSearchKeyboard()/applyPalette() 访问该列表。 */
    private val searchKeyButtons = ArrayList<TextView>()

    // ---- 列表 ----
    private val scroll = ScrollView(context)
    private val listContainer = LinearLayout(context)
    private val footer = TextView(context)

    // ---- 长按操作面板（面板内自绘，不用 PopupWindow，避免输入法窗口 token 问题） ----
    private val sheetHost = FrameLayout(context)

    init {
        // 不透明面板底，覆盖键盘区；onDraw 按深色模式切换为 #1B1B1F
        setBackgroundColor(0xFFF7F7F5.toInt())
        isClickable = true

        // 第一行：返回 + 居中标题 + 右侧列表/设置
        backIcon = iconButton(ICON_BACK, "返回键盘") { onClose?.invoke() }
        row1.addView(backIcon, LayoutParams(dp(40f), dp(40f), Gravity.START or Gravity.CENTER_VERTICAL).apply {
            marginStart = dp(6f)
        })

        titleView.text = ClipPanelPolicy.TITLE
        titleView.gravity = Gravity.CENTER
        titleView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
        titleView.includeFontPadding = false
        titleView.maxLines = 1
        titleView.setTypeface(mediumFont)
        titleView.contentDescription = "剪贴板标题"
        row1.addView(titleView, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT, Gravity.CENTER))

        listIcon = iconButton(ICON_LIST, "批量管理") { toggleManage() }
        val sBtn = iconButton(ICON_SEARCH, "搜索剪贴板") { toggleSearch() }
        searchButton = sBtn
        rightActions.orientation = LinearLayout.HORIZONTAL
        rightActions.gravity = Gravity.CENTER_VERTICAL
        rightActions.addView(sBtn, LinearLayout.LayoutParams(dp(40f), dp(40f)))
        rightActions.addView(listIcon, LinearLayout.LayoutParams(dp(40f), dp(40f)))
        row1.addView(rightActions, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT,
            Gravity.END or Gravity.CENTER_VERTICAL).apply { marginEnd = dp(4f) })

        // 第二行：计数 + 管理动作
        countView.gravity = Gravity.CENTER
        countView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
        countView.includeFontPadding = false
        countView.maxLines = 1
        countView.contentDescription = "剪贴板条目计数"
        row2.addView(countView, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT, Gravity.CENTER))
        actionView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
        actionView.includeFontPadding = false
        actionView.setTypeface(mediumFont)
        actionView.gravity = Gravity.CENTER
        actionView.setPadding(dp(10f), dp(2f), dp(10f), dp(2f))
        actionView.visibility = GONE
        actionView.setOnClickListener { onClear?.invoke() }
        row2.addView(actionView, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT,
            Gravity.END or Gravity.CENTER_VERTICAL).apply { marginEnd = dp(8f) })

        // 列表滚动区
        scroll.isVerticalScrollBarEnabled = false
        scroll.overScrollMode = OVER_SCROLL_NEVER
        scroll.clipToPadding = false
        scroll.setPadding(dp(10f), dp(2f), dp(10f), dp(2f))
        listContainer.orientation = LinearLayout.VERTICAL
        scroll.addView(listContainer, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))

        footer.gravity = Gravity.CENTER
        footer.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
        footer.includeFontPadding = false
        footer.setPadding(dp(8f), dp(2f), dp(8f), dp(4f))
        footer.visibility = GONE

        sheetHost.visibility = GONE
        sheetHost.setOnClickListener { hideSheet() }

        // 搜索展示行 + 内置小键盘（点按输入，不依赖系统软键盘）
        searchRow.visibility = GONE
        searchDisplay.apply {
            gravity = Gravity.CENTER_VERTICAL
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setPadding(dp(10f), 0, dp(10f), 0)
            contentDescription = "剪贴板搜索关键词"
        }
        searchRow.addView(searchDisplay, LayoutParams(LayoutParams.MATCH_PARENT, dp(34f)))
        miniKeyboard.orientation = LinearLayout.VERTICAL
        miniKeyboard.visibility = GONE
        searchRow.setOnClickListener { }
        addView(row1, LayoutParams(LayoutParams.MATCH_PARENT, dp(48f)))
        addView(row2, LayoutParams(LayoutParams.MATCH_PARENT, dp(22f)))
        addView(searchRow, LayoutParams(LayoutParams.MATCH_PARENT, dp(34f)))
        addView(miniKeyboard, LayoutParams(LayoutParams.MATCH_PARENT, dp(112f)))
        addView(scroll, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        addView(footer, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        addView(sheetHost, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))

        rebuildSearchKeyboard()
        applyPalette()
        rebuildList()
    }

    private fun dp(v: Float): Int = (v * density + 0.5f).toInt()

    // ------------------------------------------------------------------
    // 图标（Canvas 自绘，避免字体 emoji 在不同机型变彩色/缺字形）
    // ------------------------------------------------------------------

    private inner class IconView(private val kind: Int, desc: String) : View(context) {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }
        private val path = Path()
        private var iconColor: Int = 0xFF1B1B20.toInt()

        init {
            contentDescription = desc
            isClickable = true
            isFocusable = true
        }

        fun setIconColor(color: Int) {
            if (iconColor != color) {
                iconColor = color
                invalidate()
            }
        }

        override fun onDraw(canvas: Canvas) {
            val w = width.toFloat()
            val h = height.toFloat()
            val cx = w / 2f
            val cy = h / 2f
            val s = minOf(w, h)
            val r = s * 0.28f
            paint.color = iconColor
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = s * 0.065f
            when (kind) {
                ICON_BACK -> {
                    paint.strokeWidth = s * 0.075f
                    path.reset()
                    path.moveTo(cx + r * 0.55f, cy - r * 1.0f)
                    path.lineTo(cx - r * 0.55f, cy)
                    path.lineTo(cx + r * 0.55f, cy + r * 1.0f)
                    canvas.drawPath(path, paint)
                }
                ICON_LIST -> {
                    val left = cx - r * 0.95f
                    val right = cx + r * 1.05f
                    for (i in 0..2) {
                        val y = cy + (i - 1) * r * 0.72f
                        paint.style = Paint.Style.FILL
                        canvas.drawCircle(left, y, r * 0.15f, paint)
                        paint.style = Paint.Style.STROKE
                        canvas.drawLine(left + r * 0.42f, y, right, y, paint)
                    }
                }
                ICON_SEARCH -> {
                    val cx0 = cx - r * 0.28f
                    val cy0 = cy - r * 0.28f
                    canvas.drawCircle(cx0, cy0, r * 0.58f, paint)
                    canvas.drawLine(cx0 + r * 0.42f, cy0 + r * 0.42f, cx + r * 0.9f, cy + r * 0.9f, paint)
                }
                ICON_CHEVRON_DOWN, ICON_CHEVRON_UP -> {
                    val down = kind == ICON_CHEVRON_DOWN
                    path.reset()
                    val y0 = cy + (if (down) -r * 0.22f else r * 0.22f)
                    val y1 = cy + (if (down) r * 0.30f else -r * 0.30f)
                    path.moveTo(cx - r * 0.58f, y0)
                    path.lineTo(cx, y1)
                    path.lineTo(cx + r * 0.58f, y0)
                    canvas.drawPath(path, paint)
                }
                ICON_CLOSE -> {
                    canvas.drawLine(cx - r * 0.5f, cy - r * 0.5f, cx + r * 0.5f, cy + r * 0.5f, paint)
                    canvas.drawLine(cx + r * 0.5f, cy - r * 0.5f, cx - r * 0.5f, cy + r * 0.5f, paint)
                }
            }
        }
    }

    private fun iconButton(kind: Int, desc: String, onClick: () -> Unit): IconView =
        IconView(kind, desc).apply {
            setOnClickListener { onClick() }
        }

    // ------------------------------------------------------------------
    // 卡片 / 色调
    // ------------------------------------------------------------------

    private fun cardBackground(): GradientDrawable {
        val c = colors
        return GradientDrawable(
            GradientDrawable.Orientation.TOP_BOTTOM,
            intArrayOf(c.cardTop, c.cardBottom)
        ).apply {
            cornerRadius = dp(16f).toFloat()
            setStroke(dp(1f), c.cardStroke)
        }
    }

    private fun rounded(color: Int, radiusDp: Float, strokeColor: Int = 0, strokeDp: Float = 0f): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(radiusDp).toFloat()
            setColor(color)
            if (strokeColor != 0 && strokeDp > 0f) setStroke(dp(strokeDp).coerceAtLeast(1), strokeColor)
        }

    private fun applyPalette() {
        // 自绘不透明面板底（浅色 #F7F7F5 / 深色 #1B1B1F），不依赖透明透出下层键盘；点击空白也消费触摸
        setBackgroundColor(if (dark) 0xFF1B1B1F.toInt() else 0xFFF7F7F5.toInt())
        isClickable = true
        titleView.setTextColor(textPrimary)
        backIcon.setIconColor(textPrimary)
        listIcon.setIconColor(if (manage) accent else textPrimary)
        countView.setTextColor(textSecondary)
        actionView.setTextColor(danger)
        footer.setTextColor(textSecondary)
        searchDisplay.setTextColor(if (searchQuery.isEmpty()) textSecondary else textPrimary)
        searchDisplay.background = rounded(if (dark) 0x1FFFFFFF else 0xFFFFFFFF.toInt(), 12f, colors.cardStroke)
        searchButton?.setIconColor(if (searchActive) accent else textPrimary)
        for (b in searchKeyButtons) {
            val isAction = (b.tag as? String) == "action"
            b.setTextColor(if (isAction) accent else textPrimary)
            b.background = rounded(if (isAction) 0x14FFFFFF else if (dark) 0x1FFFFFFF else 0xFFFFFFFF.toInt(), 8f, colors.cardStroke)
        }
    }

    // ---- 搜索：内置 26 字母小键盘 ----
    private fun rebuildSearchKeyboard() {
        miniKeyboard.removeAllViews()
        searchKeyButtons.clear()
        val rows = listOf("abcdefghi", "jklmnopqr", "stuvwxyz")
        for ((ri, letters) in rows.withIndex()) {
            val row = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
            for ((ci, ch) in letters.withIndex()) {
                val b = makeSearchKey(ch.toString(), "搜索字母 $ch") { appendSearchChar(ch) }
                row.addView(b, LinearLayout.LayoutParams(0, dp(26f), 1f).apply {
                    marginEnd = if (ci < letters.length - 1) dp(2f) else 0
                    bottomMargin = dp(2f)
                })
            }
            if (ri == 2) {
                row.addView(makeSearchKey("⌫", "删除搜索字母", "action") { deleteSearchChar() },
                    LinearLayout.LayoutParams(0, dp(26f), 1f).apply { bottomMargin = dp(2f) })
            } else {
                row.addView(View(context), LinearLayout.LayoutParams(0, 1, 1f))
            }
            miniKeyboard.addView(row)
        }
        val bottom = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
        bottom.addView(makeSearchKey("空格", "搜索加空格", "action") { appendSearchChar(' ') },
            LinearLayout.LayoutParams(0, dp(26f), 1.5f).apply { marginEnd = dp(2f) })
        bottom.addView(makeSearchKey("清空", "清空搜索词", "action") { clearSearchQuery() },
            LinearLayout.LayoutParams(0, dp(26f), 1f).apply { marginEnd = dp(2f) })
        bottom.addView(makeSearchKey("完成", "结束搜索", "action") { toggleSearch(false) },
            LinearLayout.LayoutParams(0, dp(26f), 1f))
        miniKeyboard.addView(bottom)
    }

    private fun makeSearchKey(label: String, desc: String, tag: String = "letter", click: () -> Unit): TextView =
        TextView(context).apply {
            text = label
            contentDescription = desc
            gravity = Gravity.CENTER
            setTextSize(TypedValue.COMPLEX_UNIT_SP, if (label.length > 1) 12.5f else 15f)
            setTypeface(mediumFont)
            this.tag = tag
            isClickable = true
            setOnClickListener { click() }
            searchKeyButtons.add(this)
        }

    private fun toggleSearch(force: Boolean? = null) {
        val next = force ?: !searchActive
        if (next == searchActive) return
        searchActive = next
        if (!searchActive) searchQuery = ""
        searchRow.visibility = if (searchActive) VISIBLE else GONE
        miniKeyboard.visibility = if (searchActive) VISIBLE else GONE
        row2.visibility = if (searchActive) GONE else VISIBLE
        hideSheet()
        applyPalette()
        rebuildList()
        requestLayout()
        invalidate()
    }

    private fun appendSearchChar(ch: Char) {
        if (searchQuery.length >= 32) return
        searchQuery += ch
        refreshSearchDisplay()
        rebuildList()
        requestLayout()
        invalidate()
    }

    private fun deleteSearchChar() {
        if (searchQuery.isEmpty()) return
        searchQuery = searchQuery.dropLast(1)
        refreshSearchDisplay()
        rebuildList()
        requestLayout()
        invalidate()
    }

    private fun clearSearchQuery() {
        if (searchQuery.isEmpty()) return
        searchQuery = ""
        refreshSearchDisplay()
        rebuildList()
        requestLayout()
        invalidate()
    }

    private fun refreshSearchDisplay() {
        searchDisplay.text = if (searchQuery.isEmpty()) "输入关键词搜索剪贴板…" else "搜索：$searchQuery"
        searchDisplay.setTextColor(if (searchQuery.isEmpty()) textSecondary else textPrimary)
    }

    private fun toggleManage() {
        manage = !manage
        applyPalette()
        rebuildList()
        requestLayout()
        invalidate()
    }

    // ------------------------------------------------------------------
    // 列表重建
    // ------------------------------------------------------------------

    private fun rebuildList() {
        val total = items.size
        val q = searchQuery.trim()
        val filtered = if (q.isEmpty()) items.indices.toList() else items.indices.filter {
            items[it].text.contains(q, ignoreCase = true)
        }
        visible = filtered
        countView.text = if (searchActive && q.isNotEmpty()) {
            "找到 ${filtered.size} / $total 条"
        } else {
            ClipPanelPolicy.countLabel(total)
        }
        actionView.text = "清空全部"
        actionView.visibility = if (manage) VISIBLE else GONE
        searchDisplay.text = if (searchActive && q.isNotEmpty()) "搜索：$q" else if (searchActive) "输入关键词搜索剪贴板…" else ""
        listContainer.removeAllViews()
        if (total == 0) {
            listContainer.addView(makeEmptyState(),
                LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
            footer.visibility = GONE
            footer.text = ""
        } else if (filtered.isEmpty()) {
            listContainer.addView(makeNoMatchState(q),
                LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
            footer.visibility = GONE
            footer.text = ""
        } else {
            val now = System.currentTimeMillis()
            for (orig in filtered) {
                listContainer.addView(
                    makeClipCard(orig, items[orig], now),
                    LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                        bottomMargin = dp(ClipPanelPolicy.CARD_GAP_DP.toFloat())
                    }
                )
            }
            val maxRows = if (searchActive) 2 else ClipPanelPolicy.MAX_VISIBLE_ROWS
            if (ClipPanelPolicy.hasMore(filtered.size, maxRows)) {
                footer.text = context.getString(R.string.clipboard_more_footer, ClipPanelPolicy.moreLabel(filtered.size, maxRows))
                footer.visibility = VISIBLE
            } else {
                footer.visibility = GONE
                footer.text = ""
            }
        }
    }

    private fun makeNoMatchState(query: String): View {
        val box = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            background = cardBackground()
            setPadding(dp(20f), dp(26f), dp(20f), dp(26f))
        }
        box.addView(TextView(context).apply {
            text = "没有匹配「$query」的剪贴板内容"
            setTextColor(textPrimary)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f)
            setTypeface(mediumFont)
            gravity = Gravity.CENTER
        })
        box.addView(TextView(context).apply {
            text = "可点小键盘「清空」后重新输入，或「完成」退出搜索"
            setTextColor(textSecondary)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            gravity = Gravity.CENTER
            setPadding(0, dp(6f), 0, 0)
        })
        return box
    }

    private fun makeClipCard(index: Int, entry: ClipEntry, now: Long): View {
        val expanded = expandedClip == index
        val card = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = cardBackground()
            setPadding(dp(12f), dp(3f), dp(4f), dp(3f))
            contentDescription = "剪贴板条目 ${index + 1}" + (if (entry.pinned) " 已固定" else "")
            this.tag = if (expanded) expandedTag else cardTag
        }
        if (entry.pinned) {
            val bar = View(context).apply { background = rounded(accent, 2f) }
            card.addView(bar, LinearLayout.LayoutParams(dp(3f), dp(18f)).apply { rightMargin = dp(8f) })
        }
        val previewText = if (expanded) {
            if (entry.text.length > MAX_FULL_CHARS) entry.text.substring(0, MAX_FULL_CHARS) + "…" else entry.text
        } else {
            val single = entry.text.replace('\r', ' ').replace('\n', ' ')
            if (single.length > MAX_FULL_CHARS) single.substring(0, MAX_FULL_CHARS) + "…" else single
        }
        val approxDp = if (lastCardHeightPx > 0) lastCardHeightPx / density else 40f
        val preview = TextView(context).apply {
            text = previewText
            setTextColor(textPrimary)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
            includeFontPadding = false
            maxLines = ClipPanelPolicy.previewMaxLines(approxDp, expanded)
            ellipsize = if (expanded) null else TextUtils.TruncateAt.END
            setLineSpacing(0f, 0.95f)
        }
        card.addView(preview, LinearLayout.LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))

        if (manage) {
            val del = TextView(context).apply {
                text = "删除"
                setTextColor(danger)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                setTypeface(mediumFont)
                gravity = Gravity.CENTER
                minHeight = dp(36f)
                minWidth = dp(44f)
                setPadding(dp(8f), dp(4f), dp(10f), dp(4f))
                contentDescription = "删除条目 ${index + 1}"
                setOnClickListener { onDelete?.invoke(index) }
            }
            card.addView(del)
            // 管理态点击卡片切换固定（长按仍打开操作面板）
            card.setOnClickListener { onPin?.invoke(index) }
        } else {
            val chev = IconView(if (expanded) ICON_CHEVRON_UP else ICON_CHEVRON_DOWN,
                if (expanded) "收起全文" else "展开全文").apply {
                setIconColor(textSecondary)
                setOnClickListener { toggleExpandClip(index) }
            }
            card.addView(chev, LinearLayout.LayoutParams(dp(36f), dp(36f)))
            card.setOnClickListener { onPick?.invoke(entry.text) }
        }
        card.setOnLongClickListener {
            showClipSheet(index, entry)
            true
        }
        return card
    }

    private fun toggleExpandClip(index: Int) {
        if (index !in items.indices) return
        expandedClip = if (expandedClip == index) -1 else index
        rebuildList()
        requestLayout()
        invalidate()
    }

    private fun makeEmptyState(): View {
        val box = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            background = cardBackground()
            setPadding(dp(20f), dp(28f), dp(20f), dp(28f))
        }
        box.addView(TextView(context).apply {
            text = "剪贴板还是空的"
            setTextColor(textPrimary)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            setTypeface(mediumFont)
            gravity = Gravity.CENTER
        })
        box.addView(TextView(context).apply {
            text = "仅在本机保存最近 ${ClipboardStore.MAX_ITEMS} 条，单条上限 ${ClipboardStore.MAX_ITEM_CHARS} 字；密码/验证码等敏感输入框不采集，复制文字后会自动出现在这里"
            setTextColor(textSecondary)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            gravity = Gravity.CENTER
            setPadding(0, dp(6f), 0, 0)
        })
        return box
    }

    // ------------------------------------------------------------------
    // 长按操作面板
    // ------------------------------------------------------------------

    private fun sheetAction(label: String, color: Int, click: () -> Unit): TextView =
        TextView(context).apply {
            text = label
            setTextColor(color)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            gravity = Gravity.CENTER
            minHeight = dp(44f)
            contentDescription = label
            setOnClickListener { click() }
        }

    private fun showClipSheet(index: Int, entry: ClipEntry) {
        sheetHost.removeAllViews()
        val c = colors
        sheetHost.setBackgroundColor(c.scrim)
        val sheet = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12f), dp(10f), dp(12f), dp(8f))
            background = rounded(c.sheetBg, 20f, c.sheetStroke, 1f)
            isClickable = true
            setOnClickListener { }
        }
        sheet.addView(TextView(context).apply {
            text = safePreview(entry.text, 48)
            setTextColor(textSecondary)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            gravity = Gravity.CENTER
            setPadding(0, dp(2f), 0, dp(6f))
        })
        sheet.addView(sheetAction(if (entry.pinned) "取消固定" else "固定", accent) {
            hideSheet()
            onPin?.invoke(index)
        })
        sheet.addView(sheetAction("删除", danger) {
            hideSheet()
            onDelete?.invoke(index)
        })
        sheet.addView(sheetAction("取消", textSecondary) { hideSheet() })
        sheetHost.addView(sheet, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT,
            Gravity.BOTTOM).apply {
            marginStart = dp(10f)
            marginEnd = dp(10f)
            bottomMargin = dp(8f)
        })
        sheetHost.visibility = VISIBLE
        requestLayout()
        invalidate()
    }

    private fun hideSheet() {
        if (sheetHost.visibility == GONE) return
        sheetHost.removeAllViews()
        sheetHost.visibility = GONE
        requestLayout()
        invalidate()
    }

    // ------------------------------------------------------------------
    // 测量与布局：面板高度 = 键盘区域整块高度；首屏恰好按 5 槽位均分
    // ------------------------------------------------------------------

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val w = MeasureSpec.getSize(widthMeasureSpec)
        val ws = MeasureSpec.makeMeasureSpec(w, MeasureSpec.EXACTLY)
        val row1H = dp(48f)
        val row2H = if (searchActive) 0 else dp(22f)
        row1.measure(ws, MeasureSpec.makeMeasureSpec(row1H, MeasureSpec.EXACTLY))
        if (row2H > 0) row2.measure(ws, MeasureSpec.makeMeasureSpec(row2H, MeasureSpec.EXACTLY))
        val searchH = if (searchActive) dp(34f) else 0
        if (searchActive) searchRow.measure(ws, MeasureSpec.makeMeasureSpec(searchH, MeasureSpec.EXACTLY))
        val kbH = if (searchActive) dp(112f) else 0
        if (searchActive) miniKeyboard.measure(ws, MeasureSpec.makeMeasureSpec(kbH, MeasureSpec.EXACTLY))
        footer.measure(ws, MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED))
        val footerH = if (footer.visibility == VISIBLE) footer.measuredHeight else 0
        val headerH = row1H + row2H + searchH + kbH

        val hMode = MeasureSpec.getMode(heightMeasureSpec)
        val hSize = MeasureSpec.getSize(heightMeasureSpec)
        val fallbackH = headerH + dp(170f) + footerH
        val panelH = if (hMode == MeasureSpec.EXACTLY) hSize else fallbackH

        val available = (panelH - headerH - footerH).coerceAtLeast(1)
        val total = if (searchActive && searchQuery.isNotEmpty()) visible.size else items.size
        val maxRows = if (searchActive) 2 else ClipPanelPolicy.MAX_VISIBLE_ROWS
        val slot = ClipPanelPolicy.cardSlotPx(available, maxRows)
        val stride = slot.coerceAtLeast(1)
        val listH = if (total == 0) {
            available
        } else {
            ClipPanelPolicy.scrollHeightPx(available, stride, total, maxRows).let {
                if (it > 0) it else minOf(available, stride)
            }
        }
        listHeightPx = listH

        val gapPx = dp(ClipPanelPolicy.CARD_GAP_DP.toFloat())
        val cardH = (slot - gapPx).coerceAtLeast(1)
        lastCardHeightPx = cardH
        for (i in 0 until listContainer.childCount) {
            val child = listContainer.getChildAt(i)
            val lp = child.layoutParams as? LinearLayout.LayoutParams ?: continue
            val want = when (child.tag) {
                cardTag -> cardH
                expandedTag -> LayoutParams.WRAP_CONTENT
                else -> continue
            }
            if (lp.height != want) lp.height = want
        }

        scroll.measure(ws, MeasureSpec.makeMeasureSpec(listH, MeasureSpec.EXACTLY))
        if (sheetHost.visibility == VISIBLE) {
            sheetHost.measure(ws, MeasureSpec.makeMeasureSpec(panelH, MeasureSpec.EXACTLY))
        }
        setMeasuredDimension(w, panelH)
    }

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        val w = right - left
        val h = bottom - top
        var y = 0
        row1.layout(0, y, w, y + row1.measuredHeight)
        y += row1.measuredHeight
        if (!searchActive) {
            row2.layout(0, y, w, y + row2.measuredHeight)
            y += row2.measuredHeight
        }
        if (searchActive) {
            searchRow.layout(0, y, w, y + searchRow.measuredHeight)
            y += searchRow.measuredHeight
            miniKeyboard.layout(0, y, w, y + miniKeyboard.measuredHeight)
            y += miniKeyboard.measuredHeight
        }
        val lh = listHeightPx
        scroll.layout(0, y, w, y + lh)
        y += lh
        if (footer.visibility == VISIBLE) {
            footer.layout(0, y, w, y + footer.measuredHeight)
        }
        if (sheetHost.visibility == VISIBLE) {
            sheetHost.layout(0, 0, w, h)
        }
    }

    // ------------------------------------------------------------------
    // 对外 API（与 ImeService 兼容）
    // ------------------------------------------------------------------

    /** 刷新剪贴板列表；索引 i 与 [list] 下标一致，onDelete(i) / onPin(i) 复用同一索引 */
    fun refresh(list: List<ClipEntry>) {
        hideSheet()
        items = list
        if (expandedClip !in list.indices) expandedClip = -1
        if (manage && list.isEmpty()) manage = false
        rebuildList()
        requestLayout()
        invalidate()
    }

    /** 深浅主题切换时实时换肤（不重建面板） */
    fun setDarkMode(darkMode: Boolean) {
        if (dark == darkMode) return
        dark = darkMode
        applyPalette()
        rebuildList()
        requestLayout()
        invalidate()
    }

    /** 当前是否已加载剪贴板内容 */
    fun hasContent(): Boolean = items.isNotEmpty()

    /** 首屏可见卡片数（最多 5） */
    fun visibleRowCount(): Int = ClipPanelPolicy.visibleRows(items.size)

    /** 当前是否处于搜索态（测试/宿主检查用） */
    fun isSearchActive(): Boolean = searchActive

    /** 搜索态是否命中可展示项 */
    fun visibleCount(): Int = if (searchActive && searchQuery.isNotEmpty()) visible.size else items.size

    private fun safePreview(raw: String, max: Int): String {
        val single = raw.replace('\n', ' ').replace('\r', ' ')
        return if (single.length > max) single.substring(0, max) + "…" else single
    }

    private companion object {
        const val ICON_BACK = 0
        const val ICON_LIST = 1
        const val ICON_SEARCH = 2
        const val ICON_CHEVRON_DOWN = 3
        const val ICON_CHEVRON_UP = 4
        const val ICON_CLOSE = 5
        const val MAX_FULL_CHARS = 4000
    }
}
