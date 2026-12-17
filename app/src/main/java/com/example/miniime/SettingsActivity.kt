package com.example.miniime

import android.app.Activity
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.text.InputFilter
import android.text.InputType
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.WindowInsets
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast

/**
 * 极简设置页（本地 SharedPreferences，无权限、无联网）：
 * 键盘高度、候选显示个数、按键放大预览、个人词库（自定义词条/清空）、重置学习数据、清空剪贴板历史，
 * 以及隐私/行为/词典说明。
 * 入口：系统「输入法」设置里 MiniIME 详情页；键盘工具栏的 ⚙ 按钮；长按空格。
 */
class SettingsActivity : Activity() {

    private lateinit var heightRow: LinearLayout
    private lateinit var candRow: LinearLayout
    private lateinit var phraseList: LinearLayout
    private lateinit var phraseEmpty: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        title = getString(R.string.settings_title)

        val density = resources.displayMetrics.density
        fun dp(v: Int) = (v * density + 0.5f).toInt()
        val padding = dp(20)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(padding, padding, padding, padding)
        }

        // 深色无标题栏主题下自绘页头标题
        root.addView(TextView(this).apply {
            text = getString(R.string.settings_title)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 22f)
            setTextColor(0xFFECECEC.toInt())
            setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL))
            setPadding(0, dp(4), 0, dp(8))
        })

        // ---- 键盘高度 ----
        root.addView(sectionTitle("键盘高度"))
        heightRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        root.addView(heightRow)

        // ---- 候选个数 ----
        root.addView(sectionTitle("候选固定显示个数"))
        candRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        root.addView(candRow)

        // ---- 按键预览 ----
        val sw = Switch(this).apply {
            text = "按下按键时显示放大预览"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            isChecked = Prefs.keyPreview(this@SettingsActivity)
            setOnCheckedChangeListener { _, checked -> Prefs.setKeyPreview(this@SettingsActivity, checked) }
        }
        root.addView(sw, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(18)
            bottomMargin = dp(8)
        })

        // ---- 通透质感与透明度调节 ----
        root.addView(sectionTitle("通透质感与透明度调节"))
        root.addView(hintText("调节后返回聊天界面重新呼出键盘即刻生效（0% 全透明 ~ 100% 实色）；高斯模糊仅在系统支持局部窗口模糊的设备上生效，不支持时保持清晰半透明底。"))

        fun sliderRow(labelFmt: String, min: Int, max: Int, cur: Int, suffix: String, onChange: (Int) -> Unit) {
            val label = TextView(this).apply {
                text = String.format(labelFmt, cur) + suffix
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
                setTextColor(0xFFECECEC.toInt())
            }
            val seek = SeekBar(this).apply {
                this.max = max - min
                progress = (cur - min).coerceIn(0, this.max)
                setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                    override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                        // 拖动时只刷新标签文字，不每像素写一次 SharedPreferences
                        val v = progress + min
                        label.text = String.format(labelFmt, v) + suffix
                    }
                    override fun onStartTrackingTouch(sb: SeekBar?) {}
                    override fun onStopTrackingTouch(sb: SeekBar?) {
                        onChange((sb?.progress ?: 0) + min)
                    }
                })
            }
            root.addView(label, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(6) })
            root.addView(seek, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        }
        sliderRow("深色模式背景不透明度：%d", 0, 100, Prefs.bgOpacity(this), "%") { v -> Prefs.setBgOpacity(this, v) }
        sliderRow("高斯模糊强度：%d", 0, 120, Prefs.blurDp(this), " dp") { v -> Prefs.setBlurDp(this, v) }

        val cornerSw = Switch(this).apply {
            text = "开启键盘圆角"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            isChecked = Prefs.corners(this@SettingsActivity)
            setOnCheckedChangeListener { _, checked -> Prefs.setCorners(this@SettingsActivity, checked) }
        }
        root.addView(cornerSw, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(8)
        })

        root.addView(actionButton("恢复默认设置") {
            Prefs.resetAppearance(this)
            Toast.makeText(this, "已恢复默认通透设置，重新呼出键盘生效", Toast.LENGTH_SHORT).show()
            recreate()
        }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(8)
        })

        // ---- 个人词库 ----
        root.addView(sectionTitle("个人词库"))
        root.addView(hintText("添加自定义词语或短语：输入完整拼音编码即可在候选栏看到它（最多 ${UserPhrases.MAX_ITEMS} 条）。例如编码 woshiceshi → 我是测试短语。数据只保存在本机。"))

        val keyInput = inputBox("拼音编码，如 zhangsan", InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD).apply {
            filters = arrayOf(InputFilter.LengthFilter(32))
        }
        val textInput = inputBox("要上屏的词语或短语", InputType.TYPE_CLASS_TEXT).apply {
            filters = arrayOf(InputFilter.LengthFilter(64))
        }
        root.addView(keyInput, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(4)
        })
        root.addView(textInput, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(8)
        })
        root.addView(actionButton("添加到个人词库") {
            val rawKey = keyInput.text.toString().trim().lowercase()
            val text = textInput.text.toString().trim()
            when {
                rawKey.isEmpty() -> Toast.makeText(this, "请输入拼音编码", Toast.LENGTH_SHORT).show()
                text.isEmpty() -> Toast.makeText(this, "请输入词语或短语", Toast.LENGTH_SHORT).show()
                !UserPhrases.isValidKey(rawKey) ->
                    Toast.makeText(this, "拼音编码只能是 1-32 个小写字母", Toast.LENGTH_SHORT).show()
                !UserPhrases.isValidText(text) ->
                    Toast.makeText(this, "内容过长或包含非法字符", Toast.LENGTH_SHORT).show()
                else -> {
                    if (UserPhrases.add(this, rawKey, text)) {
                        keyInput.setText("")
                        textInput.setText("")
                        Toast.makeText(this, "已添加：$rawKey → $text", Toast.LENGTH_SHORT).show()
                        refreshPhrases()
                    } else {
                        Toast.makeText(this, "个人词库已满（最多 ${UserPhrases.MAX_ITEMS} 条），请先删除旧词条", Toast.LENGTH_SHORT).show()
                    }
                }
            }
        }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(8)
        })

        phraseEmpty = hintText("还没有自定义词条").apply { visibility = TextView.GONE }
        root.addView(phraseEmpty)
        phraseList = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        root.addView(phraseList)

        // ---- 联想与学习 ----
        root.addView(sectionTitle("联想与学习"))
        root.addView(hintText("输入法会自动学习你的用词习惯，上屏后给出下一词联想；学习数据只保存在本机，可随时重置。"))
        root.addView(actionButton("重置学习数据") {
            if (!NativeBridge.isLoaded) {
                Toast.makeText(this, "引擎未加载，无法重置", Toast.LENGTH_SHORT).show()
                return@actionButton
            }
            val ok = NativeBridge.resetLearning()
            Toast.makeText(
                this,
                if (ok) "已清空学习数据（个人词库保留）" else "重置失败，请稍后再试",
                Toast.LENGTH_SHORT
            ).show()
        }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(8)
            bottomMargin = dp(8)
        })

        // ---- 清空剪贴板历史 ----
        root.addView(actionButton("清空剪贴板历史") {
            ClipboardStore.save(this, emptyList())
            Toast.makeText(this, "剪贴板历史已清空", Toast.LENGTH_SHORT).show()
        }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(8)
            bottomMargin = dp(20)
        })

        // ---- 说明 ----
        val installed = DictInstaller.isInstalled(this)
        root.addView(bodyText(getString(R.string.about_privacy)))
        root.addView(bodyText(getString(R.string.about_behavior)))
        root.addView(bodyText(
            getString(
                R.string.about_dict,
                DictInstaller.DATA_VERSION,
                getString(if (installed) R.string.about_dict_ready else R.string.about_dict_pending)
            )
        ))
        root.addView(bodyText(getString(R.string.about_license)))

        val scroll = ScrollView(this).apply {
            setBackgroundColor(0xFF050505.toInt())
            isFillViewport = true
            addView(root)
            // 目标 SDK 强制边到边：自己按系统栏 + 输入法安全区留白，避免标题被状态栏压住、底部内容被导航栏/键盘挡住
            setOnApplyWindowInsetsListener { v, insets ->
                if (Build.VERSION.SDK_INT >= 30) {
                    val bars = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.ime())
                    v.setPadding(0, bars.top, 0, bars.bottom)
                } else {
                    @Suppress("DEPRECATION")
                    v.setPadding(0, insets.systemWindowInsetTop, 0, insets.systemWindowInsetBottom)
                }
                insets
            }
        }
        setContentView(scroll)
        scroll.requestApplyInsets()
        refreshChips()
        refreshPhrases()
    }

    private fun refreshChips() {
        val heights = listOf("紧凑" to 0.9f, "标准" to 1.0f, "高" to 1.08f)
        val curH = Prefs.heightScale(this)
        fillChips(heightRow, heights.map { it.first }, heights.indexOfFirst { kotlin.math.abs(it.second - curH) < 0.01f }) { idx ->
            Prefs.setHeightScale(this, heights[idx].second)
            refreshChips()
        }
        val cands = listOf(4, 5)
        val curC = Prefs.candMax(this)
        fillChips(candRow, cands.map { "$it 个" }, cands.indexOf(curC)) { idx ->
            Prefs.setCandMax(this, cands[idx])
            refreshChips()
        }
    }

    private fun refreshPhrases() {
        val density = resources.displayMetrics.density
        fun dp(v: Int) = (v * density + 0.5f).toInt()
        val list = UserPhrases.load(this)
        phraseList.removeAllViews()
        phraseEmpty.visibility = if (list.isEmpty()) TextView.VISIBLE else TextView.GONE
        for (p in list) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(12), dp(10), dp(8), dp(10))
                background = GradientDrawable().apply {
                    cornerRadius = 8f * density
                    setColor(0xFF2A2A2A.toInt())
                }
            }
            val label = TextView(this).apply {
                text = "${p.key}  →  ${p.text}"
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
                setTextColor(0xFFECECEC.toInt())
                maxLines = 2
            }
            row.addView(label, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            val del = TextView(this).apply {
                text = "删除"
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                setTextColor(0xFFE07A7A.toInt())
                setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL))
                setPadding(dp(12), dp(6), dp(12), dp(6))
                setOnClickListener {
                    UserPhrases.remove(this@SettingsActivity, p.key)
                    refreshPhrases()
                }
            }
            row.addView(del)
            phraseList.addView(row, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(6)
            })
        }
    }

    private fun fillChips(row: LinearLayout, labels: List<String>, selected: Int, onClick: (Int) -> Unit) {
        row.removeAllViews()
        val density = resources.displayMetrics.density
        fun dp(v: Int) = (v * density + 0.5f).toInt()
        labels.forEachIndexed { i, label ->
            val on = i == selected
            val tv = TextView(this).apply {
                text = label
                gravity = Gravity.CENTER
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                setTextColor(if (on) 0xFFFFFFFF.toInt() else 0xFFCCCCCC.toInt())
                setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL))
                background = GradientDrawable().apply {
                    cornerRadius = 8f * density
                    setColor(if (on) 0xFF5789DA.toInt() else 0xFF2A2A2A.toInt())
                }
                setPadding(dp(14), dp(8), dp(14), dp(8))
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    rightMargin = if (i < labels.size - 1) dp(8) else 0
                }
                setOnClickListener { onClick(i) }
            }
            row.addView(tv)
        }
    }

    private fun inputBox(hint: String, inputType: Int): EditText = EditText(this).apply {
        this.hint = hint
        setInputType(inputType)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
        setTextColor(0xFFECECEC.toInt())
        setHintTextColor(0xFF777777.toInt())
        setSingleLine(true)
        setPadding((12 * resources.displayMetrics.density).toInt(), (10 * resources.displayMetrics.density).toInt(),
            (12 * resources.displayMetrics.density).toInt(), (10 * resources.displayMetrics.density).toInt())
        background = GradientDrawable().apply {
            cornerRadius = 8f * resources.displayMetrics.density
            setColor(0xFF2A2A2A.toInt())
        }
    }

    private fun hintText(text: String): TextView = TextView(this).apply {
        this.text = text
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
        setTextColor(0xFF999999.toInt())
        setPadding(0, (4 * resources.displayMetrics.density).toInt(), 0, (8 * resources.displayMetrics.density).toInt())
    }

    private fun sectionTitle(text: String): TextView = TextView(this).apply {
        this.text = text
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
        setTextColor(0xFF888888.toInt())
        setPadding(0, (16 * resources.displayMetrics.density).toInt(), 0, (8 * resources.displayMetrics.density).toInt())
    }

    private fun actionButton(label: String, click: () -> Unit): TextView = TextView(this).apply {
        text = label
        gravity = Gravity.CENTER
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
        setTextColor(0xFFECECEC.toInt())
        background = GradientDrawable().apply {
            cornerRadius = 8f * resources.displayMetrics.density
            setColor(0xFF2A2A2A.toInt())
        }
        setPadding(0, (12 * resources.displayMetrics.density).toInt(), 0, (12 * resources.displayMetrics.density).toInt())
        setOnClickListener { click() }
    }

    /** 一段说明文字，段间留白 */
    private fun bodyText(text: String): TextView = TextView(this).apply {
        this.text = text
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
        setPadding(0, 0, 0, (18 * resources.displayMetrics.density).toInt())
    }
}
