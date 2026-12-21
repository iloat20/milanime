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
    private var activeDialog: AlertDialog? = null
    private var llmStatusView: TextView? = null
    private val ioWorker = java.util.concurrent.Executors.newSingleThreadExecutor { r ->
        Thread(r, "milanime-settings-io")
    }
    private var pendingLlmImport = false

    /** 使用传统 startActivityForResult，避免在 Activity 构造阶段接触 ActivityResult 注册表 */
    private fun launchLlmPicker() {
        try {
            pendingLlmImport = true
            @Suppress("DEPRECATION")
            startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                addCategory(Intent.CATEGORY_OPENABLE)
                type = "*/*"
            }, REQ_LLM_PACK)
        } catch (_: Throwable) {
            pendingLlmImport = false
            Toast.makeText(this, "无法打开系统文件选择器", Toast.LENGTH_SHORT).show()
        }
    }

    @Deprecated("Classic activity result keeps startup path independent from lifecycle registry")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQ_LLM_PACK) return
        pendingLlmImport = false
        val uri = if (resultCode == RESULT_OK) data?.data else null
        if (uri == null) return
        llmStatusView?.text = "正在导入本地模型，请稍候…"
        ioWorker.execute {
            val bytes = LlmPack.importFromUri(applicationContext, uri)
            runOnUiThread {
                if (bytes == null) {
                    Toast.makeText(this, "导入失败：需要有效的 GGUF 模型文件（≥4MB）", Toast.LENGTH_LONG).show()
                } else {
                    LlmPack.setEnabled(this, true)
                    Toast.makeText(this, "增强包已导入（${String.format(Locale.ROOT, "%.1f", bytes / 1048576f)} MB），返回键盘后生效", Toast.LENGTH_LONG).show()
                }
                refreshLlmStatus()
            }
        }
    }

    companion object {
        private const val REQ_LLM_PACK = 4102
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
        val systemLine = if (visibleToSystem) "系统已识别米兰键盘" else "⚠️ 系统输入法列表里找不到米兰键盘（可能是安装不完整或 Android 版本不兼容）"
        t.text = (when {
            current -> "✅ 正在使用米兰键盘\n点下面的输入框就能直接试键盘。"
            enabled -> "⚠️ 已启用，但不是当前输入法\n当前：\n" + currentImeId() + "\n点「切换输入法」选择米兰键盘。"
            else -> "❌ 系统里还没有启用米兰键盘\n只有先启用，点任何输入框才会弹出这个键盘。"
        }) + "\n\n" + systemLine
        t.setTextColor(if (current) 0xFF7BE0A8.toInt() else 0xFFFFC46B.toInt())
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

    private fun buildSettingsUi() {
        try { LlmPack.applySafetyMigration(this) } catch (_: Throwable) {}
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
            setPadding(0, dp(4), 0, dp(2))
        })
        // 页头副标题：英文标识 milanime（全小写），与中文名同处一眼可见
        root.addView(TextView(this).apply {
            text = getString(R.string.settings_subtitle)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setTextColor(0xFF8A8A8A.toInt())
            setTypeface(Typeface.create("sans-serif", Typeface.NORMAL))
            setPadding(0, 0, 0, dp(8))
        })

        // ---- 启用状态与试打 ----
        root.addView(sectionTitle("输入法状态"))
        val status = TextView(this).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setTextColor(0xFFFFC46B.toInt())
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
            setTextColor(0xFFECECEC.toInt())
            setHintTextColor(0xFF8A8A8A.toInt())
            setPadding(dp(14), dp(12), dp(14), dp(12))
            background = android.graphics.drawable.GradientDrawable().apply {
                cornerRadius = dp(14).toFloat()
                setColor(0xFF1A1A1A.toInt())
                setStroke(dp(1), 0xFF333333.toInt())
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
                setColor(0xFF0A0A0A.toInt())
                setStroke(dp(1), 0xFF2A2A2A.toInt())
            }
            setPadding(dp(4), dp(4), dp(4), dp(4))
        }
        val previewResult = TextView(this).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setTextColor(0xFF9A9A9A.toInt())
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
            previewResult.text = "✅ 键盘视图构建成功（NativeInputView 可正常初始化）"
            previewResult.setTextColor(0xFF7BE0A8.toInt())
            CrashJournal.markStage(applicationContext, "SettingsActivity.preview.ok")
        } catch (t: Throwable) {
            CrashJournal.record(this, t, "SettingsActivity.preview")
            val detail = t.stackTrace.take(3).joinToString("\n") { it.toString() }
            val brief = if (detail.length > 600) detail.take(600) + "…" else detail
            previewResult.text = StringBuilder()
                .append("❌ 键盘视图构建失败：").append(t.javaClass.simpleName)
                .append('\n').append(t.message ?: "")
                .append("\n\n").append(brief)
                .toString()
            previewResult.setTextColor(0xFFFF8A80.toInt())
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
        root.addView(hintText("默认标准档较上一版再降低约 9%（1.10→1.00），可调 0.92~1.40；返回键盘后生效。"))

        // ---- 候选个数 ----
        root.addView(sectionTitle("候选固定显示个数"))
        candRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        root.addView(candRow)
        root.addView(hintText("单字候选显示所选个数（默认 8 个），词语候选显示 6 个（与参考截图一致）；按候选实际文字宽度分配槽位并等距排布，字多时自然右移、不压缩字号；三/四字词固定 5 槽。"))

        // ---- 候选字号 ----
        root.addView(sectionTitle("候选字号"))
        val fontLabel = TextView(this).apply {
            text = String.format(Locale.ROOT, "候选字号：%.1f sp", Prefs.candFontSp(this@SettingsActivity))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            setTextColor(0xFFECECEC.toInt())
        }
        root.addView(fontLabel, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(6) })
        val fontSeek = SeekBar(this).apply {
            max = ((PreferenceRules.CAND_FONT_MAX - PreferenceRules.CAND_FONT_MIN) * 2f).toInt()
            progress = ((Prefs.candFontSp(this@SettingsActivity) - PreferenceRules.CAND_FONT_MIN) * 2f).toInt()
                .coerceIn(0, max)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                    val v = PreferenceRules.CAND_FONT_MIN + progress * 0.5f
                    fontLabel.text = String.format(Locale.ROOT, "候选字号：%.1f sp", v)
                }
                override fun onStartTrackingTouch(sb: SeekBar?) {}
                override fun onStopTrackingTouch(sb: SeekBar?) {
                    Prefs.setCandFontSp(this@SettingsActivity, PreferenceRules.CAND_FONT_MIN + (sb?.progress ?: 0) * 0.5f)
                }
            })
        }
        root.addView(fontSeek, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        root.addView(hintText("默认 19.5 sp（比旧默认大约 11%），可调 12~20 sp；全行统一字号、不压缩不缩小，返回键盘后生效。"))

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
        root.addView(hintText("背景不透明度：深色面板为 #050505、浅色为磨砂白，0% 全透 ~ 100% 实色，深浅色均生效。高斯模糊作用于面板背后，仅在系统支持局部窗口模糊的设备上生效；不可用或被流畅度降级时回退半透明暗底，保证白字可读。修改后返回聊天界面重新呼出键盘即刻生效。"))

        fun sliderRow(labelFmt: String, min: Int, max: Int, cur: Int, suffix: String, onChange: (Int) -> Unit) {
            val label = TextView(this).apply {
                text = this@SettingsActivity.getString(
                    R.string.settings_slider_label,
                    String.format(Locale.ROOT, labelFmt, cur),
                    suffix
                )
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
            try { sendBroadcast(Intent("com.milanime.ACTION_GLASS_PREFS_CHANGED").setPackage(packageName)) } catch (_: Throwable) { }
        }
        sliderRow("背景不透明度：%d", 0, 100, Prefs.bgOpacity(this), "%") { v ->
            Prefs.setBgOpacity(this, v); notifyGlassChanged()
        }
        sliderRow("高斯模糊强度：%d", 0, GlassSettingsPolicy.MAX_BLUR_DP, Prefs.blurDp(this), " dp") { v ->
            Prefs.setBlurDp(this, v); notifyGlassChanged()
        }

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
        root.addView(actionButton("恢复默认设置") {
            Prefs.resetAppearance(this)
            Toast.makeText(this, "已恢复默认通透设置，重新呼出键盘生效", Toast.LENGTH_SHORT).show()
            recreate()
        }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(8)
        })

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
            text = "模糊音全部开启（zh/z、ch/c、sh/s、n/l、f/h、r/l、k/g、un/ong 等）"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            isChecked = Prefs.fuzzyPinyinEnabled(this@SettingsActivity)
            setOnCheckedChangeListener { _, checked ->
                Prefs.setFuzzyPinyinEnabled(this@SettingsActivity, checked)
            }
        }
        root.addView(fuzzySw, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(6)
        })
        root.addView(hintText("开启后全部 13 组模糊音在完整拼音、简拼、混合简拼中生效（如 zongguo→中国、senhuogf→神火股份、k/g、un/ong、前后鼻音等）；关闭后严格按所打拼音匹配。返回键盘后生效。"))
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
        // ---- 可选小 LLM 增强包 ----
        root.addView(sectionTitle("小 LLM 语义增强（可选增强包）"))
        root.addView(hintText("可选：导入本地 GGUF 小语言模型（如 Qwen3-0.6B / Qwen2.5-0.5B 的 Q4/IQ4 量化，约 300–400 MB），仅在普通输入框停顿约 0.4 秒后对前 5 个候选做上下文语义重排；按键不等待，敏感输入框禁用。模型只在本地读取，不联网、不上传；关闭开关即释放模型内存。"))
        val llmSw = Switch(this).apply {
            text = "启用小 LLM 语义增强"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            isChecked = LlmPack.enabled(this@SettingsActivity) && LlmPack.hasValidPack(this@SettingsActivity)
            setOnCheckedChangeListener { _, checked ->
                if (checked && !LlmPack.hasValidPack(this@SettingsActivity)) {
                    isChecked = false
                    Toast.makeText(this@SettingsActivity, "请先导入本地 GGUF 增强包", Toast.LENGTH_SHORT).show()
                } else {
                    LlmPack.setEnabled(this@SettingsActivity, checked)
                    refreshLlmStatus()
                }
            }
        }
        root.addView(llmSw, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(6) })
        val llmStatus = hintText("增强包状态：读取中…")
        llmStatusView = llmStatus
        root.addView(llmStatus)
        refreshLlmStatus()
        root.addView(actionButton("导入本地 GGUF 模型…") {
            launchLlmPicker()
        })
        root.addView(actionButton("移除增强包") {
            if (!LlmPack.info(this).exists) {
                Toast.makeText(this, "尚未导入增强包", Toast.LENGTH_SHORT).show()
                return@actionButton
            }
            showManagedDialog(AlertDialog.Builder(this)
                .setTitle("移除增强包")
                .setMessage("将删除输入法私有目录中的本地 GGUF 模型并关闭小 LLM 增强，确定继续？")
                .setNegativeButton("取消", null)
                .setPositiveButton("移除") { _, _ ->
                    LlmPack.remove(this)
                    llmSw.isChecked = false
                    refreshLlmStatus()
                    Toast.makeText(this, "增强包已移除", Toast.LENGTH_SHORT).show()
                })
        }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = dp(8)
        })
        val sizeText = hintText("学习数据占用：统计中…")
        root.addView(sizeText)
        refreshLearningSize(sizeText)
        root.addView(actionButton("重置学习数据") {
            if (!NativeBridge.isLoaded) {
                Toast.makeText(this, "引擎未加载，无法重置", Toast.LENGTH_SHORT).show()
                return@actionButton
            }
            showManagedDialog(AlertDialog.Builder(this)
                .setTitle("重置学习数据")
                .setMessage("将清空个人词频、联想学习记录与「不再推荐」词表，确定继续？")
                .setNegativeButton("取消", null)
                .setPositiveButton("重置") { _, _ ->
                    val ok = resetNativeLearning()
                    if (ok) {
                        val sp = Prefs.prefs(this)
                        sp.edit()
                            .remove("hidden_words")
                            .putInt("hidden_words_ver", sp.getInt("hidden_words_ver", 0) + 1)
                            .apply()
                    }
                    Toast.makeText(
                        this,
                        if (ok) "已清空学习数据" else "重置失败，请稍后再试",
                        Toast.LENGTH_SHORT
                    ).show()
                    refreshLearningSize(sizeText)
                })
        }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(8)
            bottomMargin = dp(8)
        })

        // ---- 清空剪贴板历史 ----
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

        // ---- 说明 ----
        val installed = DictInstaller.isInstalled(this)
        root.addView(bodyText(getString(R.string.about_name_en)))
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
        root.addView(hintText(CrashJournal.summary(this)))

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
    }

    private fun showFallbackError(t: Throwable) {
        val msg = getString(R.string.settings_title) + " 初始化失败\n" +
            t.javaClass.simpleName + ": " + (t.message ?: "") + "\n\n" +
            t.stackTrace.take(4).joinToString("\n") { it.toString() }
        val tv = TextView(this).apply {
            text = msg
            setTextColor(0xFFFFFFFF.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setPadding(48, 96, 48, 48)
            setTextIsSelectable(true)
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
     * 重置引擎学习数据。设置页可能在没有输入法会话（引擎未 init）时单独打开：
     * 此时先用已安装词典初始化原生引擎再重置，避免按钮永远提示失败。
     */
    private fun resetNativeLearning(): Boolean {
        if (!NativeBridge.isLoaded) return false
        try {
            if (NativeBridge.resetLearning()) return true
            if (!DictInstaller.isInstalled(this)) return false
            val dir = DictInstaller.targetDir(this).absolutePath
            if (!NativeBridge.init(dir)) return false
            return NativeBridge.resetLearning()
        } catch (t: Throwable) {
            return false
        }
    }

    private fun refreshLlmStatus() {
        val tv = llmStatusView ?: return
        try {
            val info = LlmPack.info(this)
            tv.text = when {
                !info.exists -> "增强包状态：未导入（需自备 GGUF 小模型文件）"
                !info.valid -> "增强包状态：文件无效或不完整，请重新导入"
                else -> "增强包状态：${info.name.ifEmpty { "pack.gguf" }} · ${String.format(Locale.ROOT, "%.1f", info.sizeBytes / 1048576f)} MB · ${if (LlmPack.enabled(this)) "已启用" else "已导入未启用"}"
            }
        } catch (_: Throwable) {
            tv.text = "增强包状态：暂不可用"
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

