package com.milanime

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.WindowInsets
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import java.util.Locale

/**
 * 极简设置页（本地 SharedPreferences，无权限、无联网）：
 * 键盘高度、候选显示个数、按键放大预览、重置学习数据、清空剪贴板历史，
 * 以及隐私/行为/词典说明。
 * 入口：系统「输入法」设置里米兰键盘详情页；键盘工具栏的 ⚙ 按钮；长按空格。
 */
class SettingsActivity : Activity() {

    private lateinit var heightRow: LinearLayout
    private lateinit var candRow: LinearLayout
    private val palette by lazy { SettingsPalette.of(this) }
    private var activeDialog: AlertDialog? = null
    @Volatile private var resetInProgress = false
    private val ioWorker = java.util.concurrent.Executors.newSingleThreadExecutor { r ->
        Thread(r, "milanime-settings-io")
    }
    override fun onResume() {
        super.onResume()
        refreshImeStatus()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        CrashJournal.markStage(applicationContext, "SettingsActivity.onCreate")
        // 只在「升级后第一次打开」提示一次：证明新版本确实装上了、设置页能起来；平时不打扰
        try {
            val pi = packageManager.getPackageInfo(packageName, 0)
            val code = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) pi.longVersionCode.toInt()
            else @Suppress("DEPRECATION") pi.versionCode
            if (Prefs.consumeVersionToast(this, code)) {
                android.widget.Toast.makeText(this, "米兰键盘 v" + (pi.versionName ?: "") + " 设置页正常", android.widget.Toast.LENGTH_SHORT).show()
            }
        } catch (_: Throwable) {}
        try {
            buildSettingsUi()
        } catch (t: Throwable) {
            CrashJournal.record(this, t, "SettingsActivity.onCreate")
            showFallbackError(t)
        }
    }

    private fun enabledImeIds(): List<String> = runCatching {
        android.provider.Settings.Secure.getString(
            contentResolver, android.provider.Settings.Secure.ENABLED_INPUT_METHODS
        )?.split(':')?.filter { it.isNotBlank() } ?: emptyList()
    }.getOrDefault(emptyList())

    private fun currentImeId(): String = runCatching {
        android.provider.Settings.Secure.getString(
            contentResolver, android.provider.Settings.Secure.DEFAULT_INPUT_METHOD
        ) ?: ""
    }.getOrDefault("")

    private fun isImeEnabled(): Boolean = enabledImeIds().any { it.startsWith("$packageName/") }

    private fun isCurrentIme(): Boolean = currentImeId().startsWith("$packageName/")

    private var imeStatusText: TextView? = null

    private fun refreshImeStatus() {
        val t = imeStatusText ?: return
        val enabled = isImeEnabled()
        val current = isCurrentIme()
        val visibleToSystem = runCatching {
            val imm = getSystemService(INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager
            imm.inputMethodList.any { it.packageName == packageName }
        }.getOrDefault(false)
        val systemLine = getString(if (visibleToSystem) R.string.ime_status_system_ok else R.string.ime_status_system_missing)
        val status = when {
            current -> getString(R.string.ime_status_current)
            enabled -> getString(R.string.ime_status_enabled, currentImeId())
            else -> getString(R.string.ime_status_not_enabled)
        }
        t.text = getString(R.string.ime_status_template, status, systemLine)
        t.setTextColor(if (current) palette.ok else palette.warn)
    }

    /** 一键复制现场诊断（不含任何输入内容），用于无法连 adb 时把信息带给开发者。 */
    private fun copyDiagnostics() {
        try {
            val text = CrashJournal.diagText(this)
            val cm = getSystemService(CLIPBOARD_SERVICE) as android.content.ClipboardManager
            cm.setPrimaryClip(android.content.ClipData.newPlainText("米兰键盘 诊断", text))
            android.widget.Toast.makeText(this, "诊断信息已复制，粘贴发送即可", android.widget.Toast.LENGTH_LONG).show()
        } catch (t: Throwable) {
            android.widget.Toast.makeText(this, "复制失败：" + t.javaClass.simpleName, android.widget.Toast.LENGTH_LONG).show()
        }
    }

    private var settingsScroll: ScrollView? = null
    private var searchEntries: List<Triple<View, String, String>> = emptyList()
    private var pendingZip: ByteArray? = null
    private var pendingZipName: String = ""

    private fun buildSettingsUi() {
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
            setTextColor(palette.textPrimary)
            setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL))
            setPadding(0, dp(4), 0, dp(2))
        })
        // 页头副标题：英文标识 milanime（全小写），与中文名同处一眼可见
        root.addView(TextView(this).apply {
            text = getString(R.string.settings_subtitle)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setTextColor(palette.textSecondary)
            setTypeface(Typeface.create("sans-serif", Typeface.NORMAL))
            setPadding(0, 0, 0, dp(8))
        })

        // ---- 设置搜索（v0.9.232）：输入关键词定位到第一条匹配项，匹配含折叠的说明文本 ----
        val searchBox = android.widget.EditText(this).apply {
            hint = "搜索设置（如 剪贴板 / 模糊 / 高度 / 邮箱）"
            setSingleLine(true)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setTextColor(palette.textPrimary)
            setHintTextColor(palette.textSecondary)
            setPadding(dp(14), dp(10), dp(14), dp(10))
            background = GradientDrawable().apply {
                cornerRadius = dp(12).toFloat()
                setColor(palette.surface)
                setStroke(dp(1), palette.border)
            }
            addTextChangedListener(object : android.text.TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
                override fun afterTextChanged(s: android.text.Editable?) {
                    // 组字中的拼音中间态（j / ji / jia…）不触发定位与「未找到」提示，等选词上屏后再定位
                    if (s != null && android.view.inputmethod.BaseInputConnection.getComposingSpanStart(s) >= 0) return
                    locateSettingQuery(s?.toString().orEmpty())
                }
            })
        }
        root.addView(searchBox, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { bottomMargin = dp(4) })
        root.addView(TextView(this).apply {
            text = "每项下方的「ⓘ 说明」可点开查看完整解释；搜索只定位，不改任何设置。"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            setTextColor(palette.textHint)
            setPadding(0, dp(2), 0, dp(6))
        })

        // ---- 启用状态与试打 ----
        root.addView(sectionTitle("输入法状态"))
        val status = TextView(this).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setTextColor(palette.warn)
            setPadding(0, dp(2), 0, dp(8))
        }
        imeStatusText = status
        root.addView(status)
        root.addView(actionButton("① 去系统设置启用米兰键盘") {
            try {
                startActivity(android.content.Intent(android.provider.Settings.ACTION_INPUT_METHOD_SETTINGS))
            } catch (t: Throwable) {
                android.widget.Toast.makeText(this, "打不开系统设置：" + t.javaClass.simpleName, android.widget.Toast.LENGTH_LONG).show()
            }
        })
        root.addView(actionButton("② 切换到米兰键盘输入法") {
            try {
                val imm = getSystemService(INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager
                imm.showInputMethodPicker()
            } catch (t: Throwable) {
                android.widget.Toast.makeText(this, "切换失败：" + t.javaClass.simpleName, android.widget.Toast.LENGTH_LONG).show()
            }
        })
        val tryField = android.widget.EditText(this).apply {
            hint = "③ 点这里试键盘（会直接调起米兰键盘）"
            setSingleLine(true)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            setTextColor(palette.textPrimary)
            setHintTextColor(palette.textSecondary)
            setPadding(dp(14), dp(12), dp(14), dp(12))
            background = android.graphics.drawable.GradientDrawable().apply {
                cornerRadius = dp(14).toFloat()
                setColor(palette.surface)
                setStroke(dp(1), palette.border)
            }
            setOnClickListener {
                requestFocus()
                val imm = getSystemService(INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager
                imm.showSoftInput(this, android.view.inputmethod.InputMethodManager.SHOW_IMPLICIT)
            }
        }
        root.addView(tryField, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(10) })
        root.addView(hintText("提示：装好后如果没有桌面图标，可以在「设置 → 其他设置 → 键盘与输入法」里找到米兰键盘。"))

        // ---- 内嵌键盘自检：直接在主进程里构造与输入法窗口完全相同的输入视图 ----
        root.addView(sectionTitle("键盘自检（设置页内渲染同一套键盘）"))
        val previewBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = android.graphics.drawable.GradientDrawable().apply {
                cornerRadius = dp(18).toFloat()
                setColor(palette.surfaceAlt)
                setStroke(dp(1), palette.borderSubtle)
            }
            setPadding(dp(4), dp(4), dp(4), dp(4))
        }
        val previewResult = TextView(this).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setTextColor(palette.textMuted)
            setPadding(dp(10), dp(6), dp(10), dp(6))
            text = "正在构建键盘…"
        }
        previewBox.addView(previewResult)
        try {
            val preview = NativeInputView(this)
            preview.setChineseMode(true)
            preview.applyPrefs()
            preview.setMaxVisible(com.milanime.Prefs.candMax(this))
            preview.setCandTextSize(com.milanime.Prefs.candFontSp(this))
            previewBox.addView(preview, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                (210 * density).toInt()
            ).apply { topMargin = dp(6) })
            previewResult.text = getString(R.string.settings_preview_ok)
            previewResult.setTextColor(palette.ok)
            CrashJournal.markStage(applicationContext, "SettingsActivity.preview.ok")
        } catch (t: Throwable) {
            CrashJournal.record(this, t, "SettingsActivity.preview")
            // 普通设置页只显示可读结论，不把异常 message 或堆栈直接摊给用户；脱敏诊断见“现场诊断”。
            previewResult.text = "❌ 键盘视图构建失败：${t.javaClass.simpleName}\n详情已写入本机诊断，可通过上方「复制现场诊断」查看。"
            previewResult.setTextColor(palette.error)
            previewResult.setTextIsSelectable(true)
        }
        root.addView(previewBox, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(10) })
        root.addView(hintText("这里渲染的就是输入法窗口里的同一套视图。它正常显示、而点输入框仍弹不出键盘时，问题在系统侧（未启用 / 被 ROM 停用），不是渲染代码。"))

        // ---- 键盘高度 ----
        root.addView(sectionTitle("键盘高度"))
        heightRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        root.addView(heightRow)
        root.addView(hintText("默认标准档较上一版再降低约 9%（1.10→1.00），提供紧凑/标准/大/超大四档（0.92~1.28）；返回键盘后生效。"))

        // ---- 候选个数 ----
        root.addView(sectionTitle("候选固定显示个数"))
        candRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        root.addView(candRow)
        root.addView(hintText("折叠候选栏最多显示所选个数（默认 8 个，可选 4~8 个）；按候选实际文字宽度分配槽位并等距排布，字多时自然右移、不压缩字号，放不下时自动减少本行可见槽位。"))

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
        val pressAnimSw = Switch(this).apply {
            text = "按键按下动画（即时高亮 + 短涟漪）"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            isChecked = Prefs.keyPressAnimation(this@SettingsActivity)
            setOnCheckedChangeListener { _, checked -> Prefs.setKeyPressAnimation(this@SettingsActivity, checked) }
        }
        root.addView(pressAnimSw, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = dp(4)
        })
        root.addView(hintText("默认开启。所有键（含 Shift、退格、空格、标点等功能键）按下即出现按压底色，并在按住前 140ms 从键心扩散一次短涟漪；每帧只重绘被按下的按键区域。关闭后只保留静态按压底色，不跑动画；系统若关闭了动画时长缩放也会自动退化为静态高亮。"))
        val swipeSymbolSw = Switch(this).apply {
            text = "字母键上滑输入键顶符号/数字"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            isChecked = Prefs.swipeSymbols(this@SettingsActivity)
            setOnCheckedChangeListener { _, checked -> Prefs.setSwipeSymbols(this@SettingsActivity, checked) }
        }
        root.addView(swipeSymbolSw, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = dp(8)
        })
        root.addView(hintText("默认开启。26 键字母键按住向上滑过 14dp 后松手，输入键顶提示的符号/数字（q→1、a→-、z→@ 等），预览气泡同步显示将输入的字符；组字中（候选栏可见）自动关闭上滑，避免选词时手指纵向漂移误触。长按字母仍输出键顶字符。返回键盘后生效。"))

        // ---- 通透质感与透明度调节 ----
        root.addView(sectionTitle("通透质感与透明度调节"))
        root.addView(hintText("背景不透明度：深色为透明磨砂（半透明暗底 + 背后高斯模糊，键帽为半透明玻璃），浅色为磨砂白；0% 更通透 ~ 100% 实色，深浅色均生效。高斯模糊仅在系统支持局部窗口模糊的设备上生效；不可用或被流畅度降级时自动抬高深色底不透明度兜底，保证白字可读。修改后返回聊天界面重新呼出键盘即刻生效。"))

        fun sliderRow(labelFmt: String, min: Int, max: Int, cur: Int, suffix: String, onChange: (Int) -> Unit) {
            val label = TextView(this).apply {
                text = this@SettingsActivity.getString(
                    R.string.settings_slider_label,
                    String.format(Locale.ROOT, labelFmt, cur),
                    suffix
                )
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
                setTextColor(palette.textPrimary)
            }
            val seek = SeekBar(this).apply {
                this.max = max - min
                progress = (cur - min).coerceIn(0, this.max)
                setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                    override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                        // 拖动时只刷新标签文字，不每像素写一次 SharedPreferences
                        val v = progress + min
                        label.text = this@SettingsActivity.getString(
                            R.string.settings_slider_label,
                            String.format(Locale.ROOT, labelFmt, v),
                            suffix
                        )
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
        fun notifyGlassChanged() {
            try { sendBroadcast(Intent(ImeService.ACTION_GLASS_PREFS_CHANGED).setPackage(packageName)) } catch (_: Throwable) { }
        }
        sliderRow("背景不透明度：%d", 0, 100, Prefs.bgOpacity(this), "%") { v ->
            Prefs.setBgOpacity(this, v); notifyGlassChanged()
        }
        sliderRow("高斯模糊强度：%d", 0, GlassSettingsPolicy.MAX_BLUR_PX, Prefs.blurPx(this), " px") { v ->
            Prefs.setBlurPx(this, v); notifyGlassChanged()
        }
        root.addView(hintText("模糊半径按像素计，最高 150 px（Android 建议磨砂玻璃约 80 px，超过 150 px 会显著增加 GPU 开销）。"))

        val cornerSw = Switch(this).apply {
            text = "开启键盘圆角"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            isChecked = Prefs.corners(this@SettingsActivity)
            setOnCheckedChangeListener { _, checked -> Prefs.setCorners(this@SettingsActivity, checked) }
        }
        root.addView(cornerSw, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(8)
        })

        root.addView(actionButton("复制现场诊断信息") { copyDiagnostics() })
        root.addView(hintText("把设备信息、启动阶段与最近一次异常拼成一段文本放进剪贴板，可直接粘贴发给我，用于定位「键盘弹不出来」这类无法连 adb 的问题。"))
        root.addView(actionButton("导出诊断 ZIP（不含输入内容）") { exportDiagnosticsZip() }, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(6) })
        root.addView(hintText("把诊断文本与摘要打成 ZIP，通过系统文件选择器保存到你自己选的位置。压缩包只含版本、设备信息、启动阶段与异常摘要，不包含输入内容、剪贴板正文、词频或任何凭据。"))
        val diagSw = Switch(this).apply {
            text = "启动时显示诊断气泡（排查用）"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            isChecked = Prefs.diagToastEnabled(this@SettingsActivity)
            setOnCheckedChangeListener { _, checked ->
                Prefs.setDiagToastEnabled(this@SettingsActivity, checked)
            }
        }
        root.addView(diagSw, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(8) })
        root.addView(hintText("默认关闭，避免每次弹键盘都有气泡。只有键盘真的起不来时才会无条件提示一次失败原因。"))
        root.addView(actionButton("恢复默认外观设置") {
            Prefs.resetAppearance(this)
            // 已弹出的键盘立即收到广播刷新，无需等下次呼出
            notifyGlassChanged()
            Toast.makeText(this, "已恢复默认外观设置", Toast.LENGTH_SHORT).show()
            recreate()
        }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(8)
        })

        // ---- 标点 ----
        root.addView(sectionTitle("标点"))
        val smartPunctSw = Switch(this).apply {
            text = "智能标点（数字或英文后保持半角）"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            isChecked = Prefs.smartPunctuationEnabled(this@SettingsActivity)
            setOnCheckedChangeListener { _, checked ->
                Prefs.setSmartPunctuationEnabled(this@SettingsActivity, checked)
            }
        }
        root.addView(smartPunctSw, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(6)
        })
        root.addView(hintText("默认开启。中文模式下光标紧跟在 ASCII 数字或字母后面时，输入「,」「.」「:」保持半角（如 3.14、12:30、v1.2、gmail.com）；中文后面以及「!」「?」「;」仍输出中文标点。2 秒内对同一键再按一次，会把刚输出的半角标点改回中文「，」「。」「：」。关闭后全部按中文标点映射。"))

        val spaceConvertSw = Switch(this).apply {
            text = "中文标点后按空格转换"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            isChecked = Prefs.spaceConvertEnabled(this@SettingsActivity)
            setOnCheckedChangeListener { _, checked ->
                Prefs.setSpaceConvertEnabled(this@SettingsActivity, checked)
            }
        }
        root.addView(spaceConvertSw, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(6)
        })
        root.addView(hintText("打开后，中文模式下输入「，」「。」「！」「？」「；」「：」等中文标点后紧接按空格，会改写成对应英文标点并自动补一个空格；括号、引号、书名号和顿号只转成对应 ASCII 标点，不补空格。只在光标前仍是刚上屏的那个标点时改写，组字中、切换输入框或光标移走后不触发。默认关闭，返回键盘后生效。"))

        val doubleSpaceSw = Switch(this).apply {
            text = "中文双击空格补句号（实验）"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            isChecked = Prefs.doubleSpacePeriodEnabled(this@SettingsActivity)
            setOnCheckedChangeListener { _, checked ->
                Prefs.setDoubleSpacePeriodEnabled(this@SettingsActivity, checked)
            }
        }
        root.addView(doubleSpaceSw, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(6)
        })
        root.addView(hintText("默认关闭。打开后，中文模式空闲时 500 毫秒内连续按两次空格，若前文不是空白或行首，会把前一个空格替换为「。」；组字、空格转换和联想选词优先，不触发。英文模式的双击空格句号始终启用。"))

        val pairedSw = Switch(this).apply {
            text = "成对标点自动补全（实验）"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            isChecked = Prefs.pairedPunctuationEnabled(this@SettingsActivity)
            setOnCheckedChangeListener { _, checked ->
                Prefs.setPairedPunctuationEnabled(this@SettingsActivity, checked)
            }
        }
        root.addView(pairedSw, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(6)
        })
        root.addView(hintText("默认关闭。打开后，中文模式输入左括号/左书名号/左引号（如「（」「《」「“」）会自动补对应右半边，光标停在中间；再按对应的右半边键（如「）」「》」「”」）会跨过已补的右半，不重复输入。仅在光标后文确实仍是刚补的符号时跨过，读不到后文、移动光标、退格删除或切换输入框会清空记录，照常输入。"))

        val cornerQuoteSw = Switch(this).apply {
            text = "直角引号样式（双引号→『』，单引号→「」）"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            isChecked = Prefs.cornerQuotesEnabled(this@SettingsActivity)
            setOnCheckedChangeListener { _, checked -> Prefs.setCornerQuotesEnabled(this@SettingsActivity, checked) }
        }
        root.addView(cornerQuoteSw, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(6)
        })
        root.addView(hintText("默认关闭（输出弯引号 “”‘’）。打开后，中文模式符号页的双引号键输出『』、单引号键输出「」；配合「成对标点自动补全」可按左半边自动补右半边并跨过。只改输出字符，不改按键标签。"))

        // ---- 输入辅助（v0.9.232，v0.9.234 移除本地工具面板后保留候选/退格辅助）----
        root.addView(sectionTitle("输入辅助"))
        val emailSw = Switch(this).apply {
            text = "邮箱后缀候选（@ 后提示 @qq.com 等）"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            isChecked = Prefs.emailSuffixEnabled(this@SettingsActivity)
            setOnCheckedChangeListener { _, checked -> Prefs.setEmailSuffixEnabled(this@SettingsActivity, checked) }
        }
        root.addView(emailSw, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(6) })
        root.addView(hintText("默认开启。光标在某段邮箱地址的 @ 后时，候选栏显示匹配的常用邮箱后缀（已打域名按前缀过滤，不区分大小写；已是完整后缀时不再提示）。只读光标前最多 64 个 ASCII 字符，不联网、不落盘；密码/验证码框不触发。点按候选会替换 @ 后已打域名并补全后缀。"))
        val arithSw = Switch(this).apply {
            text = "算式结果候选（12*12 → =144）"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            isChecked = Prefs.arithmeticResultEnabled(this@SettingsActivity)
            setOnCheckedChangeListener { _, checked -> Prefs.setArithmeticResultEnabled(this@SettingsActivity, checked) }
        }
        root.addView(arithSw, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(6) })
        root.addView(hintText("默认开启。光标前末尾是完整四则算式（+ - × ÷、括号、小数、全角数字/运算符）时，候选栏显示 =结果，点按上屏；算式后已有 = 时只上屏结果。日期 2026-10-08、电话号码等数字串不会触发；除零或结果过大不显示。只读光标前最多 64 个字符，密码框不触发。"))
        val quickDelSw = Switch(this).apply {
            text = "退格上滑快速删除光标前文本"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            isChecked = Prefs.quickDeleteEnabled(this@SettingsActivity)
            setOnCheckedChangeListener { _, checked -> Prefs.setQuickDeleteEnabled(this@SettingsActivity, checked) }
        }
        root.addView(quickDelSw, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(6) })
        root.addView(hintText("默认开启。按住退格向上滑出 8dp 进入「快删待命」，松手清空光标前文本（最多 256 轮 × 4096 字符）；滑回 3dp 内取消。只做删除，不读取、不保存输入内容。按住退格仍会连删：420ms 后 8×70ms → 12×45ms → 30ms 三段加速。"))

        // ---- 联想与学习 ----
        root.addView(sectionTitle("联想与学习"))
        root.addView(hintText("输入法会自动学习你的用词习惯，上屏后给出下一词联想；学习数据只保存在本机，可随时重置。关闭自动学习后不再记录词频、新词与搭配（仅保留仍可用的已有学习数据）。"))
        val learnSw = Switch(this).apply {
            text = "自动学习新词与词频"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            isChecked = Prefs.learningEnabled(this@SettingsActivity)
            setOnCheckedChangeListener { _, checked ->
                Prefs.setLearningEnabled(this@SettingsActivity, checked)
            }
        }
        root.addView(learnSw, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(6)
        })
        val predSw = Switch(this).apply {
            text = "上屏后显示下一词联想"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            isChecked = Prefs.predictionEnabled(this@SettingsActivity)
            setOnCheckedChangeListener { _, checked -> Prefs.setPredictionEnabled(this@SettingsActivity, checked) }
        }
        root.addView(predSw, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(6)
        })
        val fuzzySw = Switch(this).apply {
            text = getString(R.string.settings_fuzzy_all_on)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            isChecked = Prefs.fuzzyPinyinEnabled(this@SettingsActivity)
            setOnCheckedChangeListener { _, checked ->
                Prefs.setFuzzyPinyinEnabled(this@SettingsActivity, checked)
            }
        }
        root.addView(fuzzySw, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(6)
        })
        root.addView(hintText("开启后 10 组模糊音在完整拼音、简拼、混合简拼中生效（如 zongguo→中国、senhuogf→神火股份、un/ong、前后鼻音等；不含 n/l、f/h，二者已取消）；关闭后严格按所打拼音匹配。返回键盘后生效。"))
        val autocorrectSw = Switch(this).apply {
            text = "自动纠正拼音笔误（相邻键误触、字母颠倒、漏打/多打）"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            isChecked = Prefs.autocorrectEnabled(this@SettingsActivity)
            setOnCheckedChangeListener { _, checked ->
                Prefs.setAutocorrectEnabled(this@SettingsActivity, checked)
            }
        }
        root.addView(autocorrectSw, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(6)
        })
        root.addView(hintText("只在当前拼音无法正常切分、或出现末尾重复字母/相邻换位等明显笔误时触发；原样拼音有合法候选时纠错不会抢占首位。关闭后不再探测或合并纠错候选，适合输入人名、术语等场景。返回键盘后生效。"))
        val neuralSw = Switch(this).apply {
            text = this@SettingsActivity.getString(R.string.settings_neural_rerank)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            isChecked = Prefs.neuralRerankEnabled(this@SettingsActivity)
            setOnCheckedChangeListener { _, checked ->
                Prefs.setNeuralRerankEnabled(this@SettingsActivity, checked)
            }
        }
        root.addView(neuralSw, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(6)
        })
        root.addView(hintText("本地 mmap int8 权重对候选尾部重排，完全离线，默认开启；关闭或权重缺失时自动使用 n-gram 排序。切换在返回键盘后生效。"))
        val phonoSw = Switch(this).apply {
            text = "PhonoP2C 整句候选（实验，仅 arm64）"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            isChecked = Prefs.phonoAssistEnabled(this@SettingsActivity)
            setOnCheckedChangeListener { _, checked ->
                Prefs.setPhonoAssistEnabled(this@SettingsActivity, checked)
            }
        }
        root.addView(phonoSw, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(6)
        })
        root.addView(hintText("端到端中文上文+连续拼音整句架构，作为附加候选排在现有引擎候选前；仅 arm64-v8a 实际加载，首次使用会解包约 48 MB 模型，其他架构/缺失资产自动回退。模型权重为 CC BY-NC 4.0（仅限非商业使用），关闭后只用现有 Rust/TFLite 管线；切换在返回键盘后生效。"))
        val sizeText = statusText("学习数据占用：统计中…")
        root.addView(sizeText)
        refreshLearningSize(sizeText)
        root.addView(actionButton("重置学习数据") {
            if (!NativeBridge.isLoaded) {
                Toast.makeText(this, "引擎未加载，无法重置", Toast.LENGTH_SHORT).show()
                return@actionButton
            }
            showManagedDialog(AlertDialog.Builder(this)
                .setTitle("重置学习数据")
                .setMessage("将清空个人词频与联想学习记录，确定继续？")
                .setNegativeButton("取消", null)
                .setPositiveButton("重置") { _, _ ->
                    if (resetInProgress) return@setPositiveButton
                    resetInProgress = true
                    val finish: (Boolean) -> Unit = { ok ->
                        resetInProgress = false
                        if (ok) {
                            val sp = Prefs.prefs(applicationContext)
                            // 沿用旧键 hidden_words_ver 作为「重置学习数据」代次，兼容已有本地预测/已上屏记忆缓存
                            sp.edit()
                                .putInt("hidden_words_ver", sp.getInt("hidden_words_ver", 0) + 1)
                                .apply()
                            ImeService.notifyLearningReset()
                        }
                        if (!isFinishing && !isDestroyed) {
                            Toast.makeText(
                                this,
                                if (ok) "已清空学习数据" else "重置失败，请稍后再试",
                                Toast.LENGTH_SHORT
                            ).show()
                            refreshLearningSize(sizeText)
                        }
                    }
                    when (ImeService.requestLearningReset { ok -> runOnUiThread { finish(ok) } }) {
                        ImeService.LearningResetDispatch.ACCEPTED -> {
                            Toast.makeText(this@SettingsActivity, "正在重置学习数据…", Toast.LENGTH_SHORT).show()
                        }
                        ImeService.LearningResetDispatch.SERVICE_NOT_READY -> {
                            finish(false)
                            Toast.makeText(this@SettingsActivity, "键盘正在初始化，请稍后再试", Toast.LENGTH_SHORT).show()
                        }
                        ImeService.LearningResetDispatch.NO_SERVICE -> {
                            runResetStandaloneAsync(finish)
                        }
                    }
                })
        }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(8)
            bottomMargin = dp(8)
        })

        // ---- 剪贴板历史开关与清空 ----
        val clipSw = Switch(this).apply {
            text = "剪贴板历史（默认关闭）"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            isChecked = Prefs.clipboardHistoryEnabled(this@SettingsActivity)
            setOnCheckedChangeListener { _, checked ->
                Prefs.setClipboardHistoryEnabled(this@SettingsActivity, checked)
            }
        }
        root.addView(clipSw, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(8) })
        root.addView(hintText("默认关闭，不读取系统剪贴板。开启后只在键盘可见且非密码/纯数字/敏感输入框时记录最近复制的文本；纯 4~8 位数字验证码也不会收录。可随时关闭或清空历史。"))
        root.addView(actionButton("清空剪贴板历史") {
            showManagedDialog(AlertDialog.Builder(this)
                .setTitle("清空剪贴板历史")
                .setMessage("将删除输入法本地保存的全部剪贴板历史，确定继续？")
                .setNegativeButton("取消", null)
                .setPositiveButton("清空") { _, _ ->
                    ClipboardStore.save(this, emptyList())
                    Toast.makeText(this, "剪贴板历史已清空", Toast.LENGTH_SHORT).show()
                })
        }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(8)
            bottomMargin = dp(20)
        })

        // ---- 说明与开源许可（v0.9.232：折叠为一条可点开的说明，页尾不再堆长文）----
        val installed = DictInstaller.isInstalledFast(this)
        val aboutText = buildString {
            append(getString(R.string.about_name_en)).append("\n\n")
            append(getString(R.string.about_privacy)).append("\n\n")
            append(getString(R.string.about_behavior)).append("\n\n")
            append(getString(R.string.about_dict, DictInstaller.DATA_VERSION,
                getString(if (installed) R.string.about_dict_ready else R.string.about_dict_pending))).append("\n\n")
            append(getString(R.string.about_license))
            append("\n\n第三方/上游边界：核心引擎 msime-engine 按 vendor Cargo.toml 声明的多许可组合分发（MPL-2.0 为主，另含 BSD/CC-BY-3.0/Unicode-3.0/Apache-2.0/MIT/WTFPL，详见 THIRD_PARTY_NOTICES）；Android 宿主壳层为米兰键盘自有实现，未复制上游 GPL-3.0 Java 代码。词库/模型来源与哈希见 docs/ 下审计记录。")
        }
        root.addView(actionButton("关于与开源许可") { showInfoDialog("关于与开源许可", aboutText) }, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(8) })
        root.addView(hintText("本机状态摘要：\n" + CrashJournal.summary(this)))

        val scroll = ScrollView(this).apply {
            setBackgroundColor(palette.bg)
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
        settingsScroll = scroll
        // 排除搜索框自身：否则「剪贴板/模糊/高度/邮箱」等示例词会先命中搜索框 hint，
        // firstMatch 返回自己（已在顶部）导致看似“搜索不跳转”。
        // 同时把「可见标题」与「说明/无障碍描述」分列，搜索优先命中标题（见 locateSettingQuery）。
        searchEntries = root.children().filter { it !== searchBox }.map { v ->
            Triple(v, collectPrimarySearchText(v), collectSecondarySearchText(v))
        }
        setContentView(scroll)
        scroll.requestApplyInsets()
        refreshChips()
    }

    private fun LinearLayout.children(): List<View> = (0 until childCount).map { getChildAt(it) }

    /** 设置项可见标题：只收集可见文字（跳过通用的「ⓘ 说明」入口文案），用于一级匹配。 */
    private fun collectPrimarySearchText(v: View): String {
        val sb = StringBuilder()
        fun walk(view: View) {
            if (view is TextView) {
                val text = view.text?.toString().orEmpty()
                if (text.isNotEmpty() && text != "ⓘ 说明") sb.append(text).append(' ')
            }
            if (view is android.view.ViewGroup) {
                for (i in 0 until view.childCount) walk(view.getChildAt(i))
            }
        }
        walk(v)
        return sb.toString()
    }

    /** 折叠说明（tag=search:...）与无障碍 contentDescription：仅标题未命中时兜底匹配。 */
    private fun collectSecondarySearchText(v: View): String {
        val sb = StringBuilder()
        fun walk(view: View) {
            (view.tag as? String)?.let { if (it.startsWith("search:")) sb.append(it.removePrefix("search:")).append(' ') }
            if (view.contentDescription != null) sb.append(view.contentDescription).append(' ')
            if (view is android.view.ViewGroup) {
                for (i in 0 until view.childCount) walk(view.getChildAt(i))
            }
        }
        walk(v)
        return sb.toString()
    }

    private fun locateSettingQuery(query: String) {
        if (SettingsSearchPolicy.tokens(query).isEmpty()) return
        val primary = searchEntries.map { it.second }
        val secondary = searchEntries.map { it.third }
        val idx = SettingsSearchPolicy.bestMatch(query, primary, secondary)
        if (idx < 0) {
            Toast.makeText(this, "未找到「$query」", Toast.LENGTH_SHORT).show()
            return
        }
        val target = searchEntries[idx].first
        val scroll = settingsScroll ?: return
        scroll.post {
            // smoothScroll 到该项顶部，留一点上方呼吸空间
            val y = (target.top - (10 * resources.displayMetrics.density).toInt()).coerceAtLeast(0)
            scroll.smoothScrollTo(0, y)
        }
    }

    private fun showInfoDialog(titleText: String, message: String) {
        val b = AlertDialog.Builder(this).setTitle(titleText).setMessage(message)
            .setPositiveButton("知道了", null)
        showManagedDialog(b)
    }

    /** 通过系统文件选择器导出诊断 ZIP；只含固定诊断文本，不含输入内容/剪贴板/词频/凭据。 */
    private fun exportDiagnosticsZip() {
        try {
            val diag = CrashJournal.diagText(this)
            val summary = CrashJournal.summary(this)
            val vName = runCatching {
                @Suppress("DEPRECATION")
                packageManager.getPackageInfo(packageName, 0).versionName
            }.getOrNull() ?: "?"
            val readme = "米兰键盘诊断包（v$vName）\n\n内容：diagnostics.txt（设备信息、启动阶段、最近异常摘要）、summary.txt（本机状态摘要）、native-stats.txt（Rust 引擎缓存命中/丢弃与阶段耗时计数，不含输入内容）。\n不包含：输入内容、剪贴板正文、个人词频、账号/凭据或任何聊天记录。\n"
            val bytes = DiagnosticsZipBuilder.build(linkedMapOf(
                "README.txt" to readme,
                "diagnostics.txt" to (diag + "\n\n" + summary),
                "summary.txt" to summary,
                "native-stats.txt" to NativeRuntimeStats.text(),
            ))
            pendingZip = bytes
            pendingZipName = "milanime-diagnostics-" +
                java.text.SimpleDateFormat("yyyyMMdd-HHmmss", Locale.ROOT).format(java.util.Date()) + ".zip"
            val intent = Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
                addCategory(Intent.CATEGORY_OPENABLE)
                type = "application/zip"
                putExtra(Intent.EXTRA_TITLE, pendingZipName)
            }
            startActivityForResult(intent, REQ_DIAG_ZIP)
        } catch (t: Throwable) {
            pendingZip = null
            Toast.makeText(this, "导出失败：" + t.javaClass.simpleName, Toast.LENGTH_LONG).show()
        }
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQ_DIAG_ZIP) return
        val bytes = pendingZip
        val uri = data?.data
        pendingZip = null
        if (resultCode != RESULT_OK || bytes == null || uri == null) {
            Toast.makeText(this, "已取消导出", Toast.LENGTH_SHORT).show()
            return
        }
        try {
            contentResolver.openOutputStream(uri)?.use { it.write(bytes) }
                ?: throw IllegalStateException("无法打开输出流")
            Toast.makeText(this, "诊断 ZIP 已导出", Toast.LENGTH_LONG).show()
        } catch (t: Throwable) {
            Toast.makeText(this, "写入失败：" + t.javaClass.simpleName, Toast.LENGTH_LONG).show()
        }
    }

    private fun statusText(text: String): TextView = TextView(this).apply {
        this.text = text
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
        setTextColor(palette.textFooter)
        setPadding(0, (4 * resources.displayMetrics.density).toInt(), 0, (8 * resources.displayMetrics.density).toInt())
    }

    private fun showFallbackError(t: Throwable) {
        // 只展示可读结论 + 异常类名；异常 message/堆栈已由 CrashJournal 脱敏记录，不直接摊给用户
        val msg = getString(R.string.settings_title) + " 初始化失败（" + t.javaClass.simpleName + "）\n\n" +
            "请点击「导出诊断 ZIP」把脱敏诊断信息发给开发者；也可尝试在系统设置中重新启用米兰键盘。"
        val tv = TextView(this).apply {
            text = msg
            setTextColor(palette.textPrimary)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setPadding(48, 96, 48, 48)
        }
        try {
            val r = android.util.TypedValue()
            theme.resolveAttribute(android.R.attr.colorBackground, r, true)
            tv.setBackgroundColor(r.data)
        } catch (_: Throwable) {}
        setContentView(tv)
    }

    private fun refreshChips() {
        val heights = listOf("紧凑" to 0.92f, "标准" to 1.00f, "大" to 1.14f, "超大" to 1.28f)
        val curH = Prefs.heightScale(this)
        fillChips(heightRow, heights.map { it.first }, heights.indexOfFirst { kotlin.math.abs(it.second - curH) < 0.01f }) { idx ->
            Prefs.setHeightScale(this, heights[idx].second)
            refreshChips()
        }
        val cands = listOf(4, 6, 8)
        val curC = Prefs.candMax(this)
        fillChips(candRow, cands.map { "$it 个" }, cands.indexOf(curC)) { idx ->
            Prefs.setCandMax(this, cands[idx])
            refreshChips()
        }
    }

    /**
     * 服务未存活时在本 Activity 的 IO 线程完成 init → reset → shutdown：
     * msime-engine Session 是线程亲和的；这里固定在一个后台线程上初始化与重置，结束后立即 shutdown 释放引擎与租约。
     * 绝不能在主线程调用 NativeBridge.init/resetLearning。
     */
    private fun runResetStandaloneAsync(onDone: (Boolean) -> Unit) {
        ioWorker.execute {
            val ok = try {
                if (!NativeBridge.isLoaded || !DictInstaller.isInstalledFast(this)) {
                    false
                } else {
                    val dir = DictInstaller.targetDir(this).absolutePath
                    if (!NativeBridge.init(dir)) {
                        false
                    } else {
                        NativeBridge.resetLearning()
                    }
                }
            } catch (t: Throwable) {
                false
            } finally {
                try { NativeBridge.shutdown() } catch (_: Throwable) {}
            }
            runOnUiThread { onDone(ok) }
        }
    }

    private fun refreshLearningSize(tv: TextView) {
        ioWorker.execute {
            if (isFinishing || isDestroyed) return@execute
            // 只统计真正的学习数据（msime_user.db 及伴生文件、translation-glosses.db）；
            // user/dictionaries/ 是引擎的词库工作副本（约 60MB，运行必需），不计入也不参与告警。
            val usage = LearningStorage.measure(java.io.File(filesDir, "msime/user"))
            val text = LearningStorage.describe(usage)
            runOnUiThread { if (!isFinishing && !isDestroyed) tv.text = text }
        }
    }

    private fun showManagedDialog(builder: AlertDialog.Builder) {
        activeDialog?.dismiss()
        val dialog = builder.create()
        activeDialog = dialog
        dialog.setOnDismissListener { if (activeDialog === dialog) activeDialog = null }
        dialog.show()
    }

    override fun onDestroy() {
        activeDialog?.dismiss()
        activeDialog = null
        ioWorker.shutdownNow()
        super.onDestroy()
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
                setTextColor(if (on) palette.onAccent else palette.textBody)
                setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL))
                background = GradientDrawable().apply {
                    cornerRadius = 8f * density
                    setColor(if (on) palette.accent else palette.borderSubtle)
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

    /**
     * v0.9.232：原先整段常驻灰字说明改为紧凑「ⓘ 说明」入口，点开弹窗看完整解释（TalkBack 读完整内容），
     * 让设置页首屏密度接近水杉 0.11.0；全文仍保存在 tag 里供搜索定位。
     */
    private fun hintText(text: String): TextView = TextView(this).apply {
        this.text = "ⓘ 说明"
        contentDescription = "查看说明：$text"
        tag = "search:$text"
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
        setTextColor(palette.link)
        setPadding(0, (3 * resources.displayMetrics.density).toInt(), 0, (9 * resources.displayMetrics.density).toInt())
        isClickable = true
        setOnClickListener { showInfoDialog("说明", text) }
    }

    private fun sectionTitle(text: String): TextView = TextView(this).apply {
        this.text = text
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
        setTextColor(palette.section)
        setPadding(0, (16 * resources.displayMetrics.density).toInt(), 0, (8 * resources.displayMetrics.density).toInt())
    }

    private fun actionButton(label: String, click: () -> Unit): TextView = TextView(this).apply {
        text = label
        gravity = Gravity.CENTER
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
        setTextColor(palette.textPrimary)
        background = GradientDrawable().apply {
            cornerRadius = 8f * resources.displayMetrics.density
            setColor(palette.borderSubtle)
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



    private companion object { const val REQ_DIAG_ZIP = 4132 }
}
