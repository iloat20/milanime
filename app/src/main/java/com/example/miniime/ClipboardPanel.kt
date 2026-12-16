package com.example.miniime

import android.content.Context
import android.graphics.Color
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
 * 剪贴板面板：点候选栏右上角的剪贴板图标弹出，盖在键盘区域上（与键盘同高），
 * 列出最近复制过的文本：点一条 → 上屏；长按一条 → 删除；右上角「清空」/「收起」。
 * 配色与键盘一致：#050505 底、#2A2A2A 圆角条目、#ECECEC 文字。
 */
class ClipboardPanel(context: Context) : LinearLayout(context) {

    var onPick: ((String) -> Unit)? = null
    var onClose: (() -> Unit)? = null
    var onClear: (() -> Unit)? = null
    var onDelete: ((Int) -> Unit)? = null

    private val density = resources.displayMetrics.density
    private val listContainer = LinearLayout(context).apply { orientation = VERTICAL }
    private val emptyView = TextView(context).apply {
        text = "暂无剪贴板内容"
        setTextColor(0xFF7F7F7F.toInt())
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
        gravity = Gravity.CENTER
    }
    private var items: List<String> = emptyList()

    init {
        orientation = VERTICAL
        setBackgroundColor(0xFF050505.toInt())

        // 顶栏：标题 + 清空 + 收起
        val header = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(14f), dp(6f), dp(8f), dp(4f))
        }
        val title = TextView(context).apply {
            text = "剪贴板"
            setTextColor(0xFFECECEC.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL))
        }
        header.addView(title, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
        header.addView(makeAction("清空") { onClear?.invoke() })
        header.addView(makeAction("收起") { onClose?.invoke() })
        addView(header, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))

        val scroll = ScrollView(context).apply {
            isVerticalScrollBarEnabled = false
            overScrollMode = OVER_SCROLL_NEVER
            clipToPadding = false
            setPadding(0, 0, 0, dp(8f))
        }
        listContainer.setPadding(0, 0, 0, 0)
        scroll.addView(listContainer, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT))
        addView(scroll, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))
    }

    private fun dp(v: Float): Int = (v * density + 0.5f).toInt()

    private fun makeAction(label: String, click: () -> Unit): TextView = TextView(context).apply {
        text = label
        setTextColor(0xFF9A9A9A.toInt())
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
        setPadding(dp(12f), dp(4f), dp(8f), dp(4f))
        setOnClickListener { click() }
    }

    fun refresh(list: List<String>) {
        items = list
        listContainer.removeAllViews()
        emptyView.visibility = if (list.isEmpty()) VISIBLE else GONE
        if (list.isEmpty()) {
            listContainer.addView(emptyView, LayoutParams(LayoutParams.MATCH_PARENT, dp(90f)))
            return
        }
        val cardBg = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = 7.5f * density
            setColor(0xFF2A2A2A.toInt())
        }
        for ((i, s) in list.withIndex()) {
            val tv = TextView(context).apply {
                text = s.replace('\n', ' ')
                setTextColor(0xFFECECEC.toInt())
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(12f), 0, dp(12f), 0)
                background = cardBg.constantState?.newDrawable()?.mutate()
                layoutParams = LayoutParams(LayoutParams.MATCH_PARENT, dp(44f)).apply {
                    leftMargin = dp(9f)
                    rightMargin = dp(9f)
                    topMargin = dp(4f)
                    bottomMargin = dp(4f)
                }
                setOnClickListener { onPick?.invoke(s) }
                setOnLongClickListener {
                    onDelete?.invoke(i)
                    true
                }
            }
            listContainer.addView(tv)
        }
    }

    /** 没有内容时用于占位的高度（和空态一样） */
    fun hasContent(): Boolean = items.isNotEmpty()
}