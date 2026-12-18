package com.example.miniime

import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.ui.platform.ComposeView
import android.app.AlertDialog
import android.net.Uri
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
import java.util.Locale

/**
 * 极简设置页（本地 SharedPreferences，无权限、无联网）：
 * 键盘高度、候选显示个数、按键放大预览、个人词库（自定义词条/清空）、重置学习数据、清空剪贴板历史，
 * 以及隐私/行为/词典说明。
 * 入口：系统「输入法」设置里 MiniIME 详情页；键盘工具栏的 ⚙ 按钮；长按空格。
 */
class SettingsActivity : ComponentActivity() {

    private lateinit var heightRow: LinearLayout
    private lateinit var candRow: LinearLayout
    private lateinit var phraseList: LinearLayout
    private lateinit var phraseEmpty: TextView
    private var pendingExportText: String? = null
    private var pendingExportCount: Int = 0
    private var activeDialog: AlertDialog? = null
    private val ioWorker = java.util.concurrent.Executors.newSingleThreadExecutor { r ->
        Thread(r, "MiniIME-settings-io")
    }

    /** 系统文件选择器结果回调（Activity Result API，替代已废弃的 startActivityForResult） */
    private val exportLauncher =
        registerForActivityResult(ActivityResultContracts.CreateDocument("text/plain")) { uri ->
            val payload = pendingExportText
            val count = pendingExportCount
            pendingExportText = null
            if (uri == null || payload == null) return@registerForActivityResult
            try {
                contentResolver.openOutputStream(uri)?.bufferedWriter(Charsets.UTF_8)?.use { it.write(payload) }
                Toast.makeText(this, "已导出 $count 条词条", Toast.LENGTH_SHORT).show()
            } catch (t: Throwable) {
                Toast.makeText(this, "导出失败：${t.message ?: "写入错误"}", Toast.LENGTH_SHORT).show()
            }
        }

    private val importLauncher =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri != null) importPhrasesFrom(uri)
        }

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

        // ---- 液态玻璃预览（Vitro）----
        root.addView(sectionTitle("液态玻璃预览 · Vitro"))
        root.addView(hintText("由 Vitro 库在 Compose 中渲染的边缘折射、色散与高光（Android 13+ 完整效果，低版本自动降级）。键盘面板背景由跨窗口背景模糊负责；Android 17 QPR2（SDK 37.2）+ 的展开候选网格还会使用系统原生 View.setBackdropRenderEffect 实时模糊下方键帽，低版本自动回退实色底。"))
        val vitroView = ComposeView(this).apply {
            // ComponentActivity 会自动向 decor 注入 Lifecycle/SavedState/ViewModelStore 宿主
            setContent { LiquidGlassPreview() }
        }
        root.addView(vitroView, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(6); bottomMargin = dp(8) })

        // ---- 键盘高度 ----
        root.addView(sectionTitle("键盘高度"))
        heightRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        root.addView(heightRow)

        // ---- 候选个数 ----
        root.addView(sectionTitle("候选固定显示个数"))
        candRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        root.addView(candRow)
        root.addView(hintText("单字候选显示所选个数（默认 8 个），词语候选显示 6 个（与参考截图一致）；固定等宽槽位，长候选仅水平方向轻微收缩。"))

        // ---- 候选字号 ----
        root.addView(sectionTitle("候选字号"))
        val fontLabel = TextView(this).apply {
            text = String.format(Locale.ROOT, "候选字号：%.1f sp", Prefs.candFontSp(this@SettingsActivity))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            setTextColor(0xFFECECEC.toInt())
        }
        root.addView(fontLabel, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(6) })
        val fontSeek = SeekBar(this).apply {
            max = 12
            progress = ((Prefs.candFontSp(this@SettingsActivity) - 12f) * 2f).toInt().coerceIn(0, 12)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                    val v = 12f + progress * 0.5f
                    fontLabel.text = String.format(Locale.ROOT, "候选字号：%.1f sp", v)
                }
                override fun onStartTrackingTouch(sb: SeekBar?) {}
                override fun onStopTrackingTouch(sb: SeekBar?) {
                    Prefs.setCandFontSp(this@SettingsActivity, 12f + (sb?.progress ?: 0) * 0.5f)
                }
            })
        }
        root.addView(fontSeek, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        root.addView(hintText("默认 17.5 sp（与参考截图字高一致），可调 12~18 sp；全行统一字号，返回键盘后生效。"))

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
            val rawKey = UserPhrases.normalizeKey(keyInput.text.toString())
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

        // 本地文本导入/导出（系统文件选择器，不申请存储权限）
        val ioRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        ioRow.addView(actionButton("导出词库") { startExportPhrases() },
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { rightMargin = dp(8) })
        ioRow.addView(actionButton("导入词库") { startImportPhrases() },
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        root.addView(ioRow, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(8)
        })
        root.addView(hintText("支持 MiniIME 文本（每行「拼音编码 词语」）与 Rime 词典 .dict.yaml（「词语 拼音 权重」）；UTF-8，导入/导出均通过系统文件选择器完成。"))

        phraseEmpty = hintText("还没有自定义词条").apply { visibility = TextView.GONE }
        root.addView(phraseEmpty)
        phraseList = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        root.addView(phraseList)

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
        root.addView(hintText("本地 chinese-ime-lm 4M int8 模型整句重排，完全离线；关闭或模型缺失时自动使用 n-gram 排序。切换在返回键盘后生效。"))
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
                .setMessage("将清空个人词频、联想学习记录与「不再推荐」词表（自定义词条保留），确定继续？")
                .setNegativeButton("取消", null)
                .setPositiveButton("重置") { _, _ ->
                    val ok = resetNativeLearning()
                    if (ok) {
                        val sp = getSharedPreferences("miniime_prefs", MODE_PRIVATE)
                        sp.edit()
                            .remove("hidden_words")
                            .putInt("hidden_words_ver", sp.getInt("hidden_words_ver", 0) + 1)
                            .apply()
                    }
                    Toast.makeText(
                        this,
                        if (ok) "已清空学习数据（个人词库保留）" else "重置失败，请稍后再试",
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
        val heights = listOf("标准" to 1.10f, "大" to 1.24f, "超大" to 1.38f)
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
                text = this@SettingsActivity.getString(R.string.settings_phrase_line, p.key, p.text)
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

    private fun startExportPhrases() {
        val list = UserPhrases.load(this)
        if (list.isEmpty()) {
            Toast.makeText(this, "个人词库为空，无可导出内容", Toast.LENGTH_SHORT).show()
            return
        }
        val sb = StringBuilder()
        for (p in list) sb.append(p.key).append('\t').append(p.text).append('\n')
        pendingExportText = sb.toString()
        pendingExportCount = list.size
        try {
            exportLauncher.launch("miniime_phrases.txt")
        } catch (t: Throwable) {
            pendingExportText = null
            Toast.makeText(this, "无法打开文件选择器", Toast.LENGTH_SHORT).show()
        }
    }

    private fun startImportPhrases() {
        try {
            importLauncher.launch(arrayOf("text/*", "application/x-yaml", "application/yaml", "application/octet-stream"))
        } catch (t: Throwable) {
            Toast.makeText(this, "无法打开文件选择器", Toast.LENGTH_SHORT).show()
        }
    }

    private fun importPhrasesFrom(uri: Uri) {
        // 文件读取与解析放设置页 ioWorker，主线程只做词库合并/保存与 UI 刷新，避免导入大文件卡 UI
        ioWorker.execute {
            val text = try {
                contentResolver.openInputStream(uri)?.bufferedReader(Charsets.UTF_8)?.use { reader ->
                    val sb = StringBuilder()
                    var total = 0
                    while (true) {
                        val line = reader.readLine() ?: break
                        if (total + line.length > MAX_IMPORT_CHARS) break
                        sb.append(line).append('\n')
                        total += line.length + 1
                    }
                    sb.toString()
                } ?: return@execute
            } catch (t: Throwable) {
                runOnUiThread {
                    if (!isFinishing && !isDestroyed) {
                        Toast.makeText(this, "导入失败：${t.message ?: "读取错误"}", Toast.LENGTH_SHORT).show()
                    }
                }
                return@execute
            }
            val parsed = try {
                PhraseImport.parse(text)
            } catch (t: Throwable) {
                runOnUiThread {
                    if (!isFinishing && !isDestroyed) {
                        Toast.makeText(this, "导入失败：${t.message ?: "解析错误"}", Toast.LENGTH_SHORT).show()
                    }
                }
                return@execute
            }
            val blankLines = if (parsed.isEmpty()) text.lineSequence().count { it.isNotBlank() } else 0
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                try {
                    val list = UserPhrases.load(this)
                    var added = 0
                    var skipped = blankLines
                    for (item in parsed) {
                        val idx = list.indexOfFirst { it.key == item.key }
                        if (idx >= 0) {
                            list[idx] = UserPhrase(item.key, item.text)
                            added++
                        } else if (list.size < UserPhrases.MAX_ITEMS) {
                            list.add(UserPhrase(item.key, item.text))
                            added++
                        } else {
                            skipped++
                        }
                    }
                    if (added > 0) UserPhrases.save(this, list)
                    refreshPhrases()
                    Toast.makeText(this, "已导入 $added 条，跳过 $skipped 条", Toast.LENGTH_SHORT).show()
                } catch (t: Throwable) {
                    Toast.makeText(this, "导入失败：${t.message ?: "读取错误"}", Toast.LENGTH_SHORT).show()
                }
            }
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

    private fun refreshLearningSize(tv: TextView) {
        ioWorker.execute {
            if (isFinishing || isDestroyed) return@execute
            var bytes = 0L
            try {
                val dir = java.io.File(filesDir, "msime/user")
                if (dir.exists()) {
                    dir.walkTopDown().forEach { f -> if (f.isFile) bytes += f.length() }
                }
            } catch (_: Throwable) {
            }
            val text = if (bytes >= 1024 * 1024) {
                if (bytes >= 20L * 1024 * 1024) {
                    String.format(Locale.ROOT, "学习数据占用：%.2f MB（体积偏大，建议重置学习数据）", bytes / 1048576f)
                } else {
                    String.format(Locale.ROOT, "学习数据占用：%.2f MB", bytes / 1048576f)
                }
            } else {
                String.format(Locale.ROOT, "学习数据占用：%.1f KB", bytes / 1024f)
            }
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

    companion object {
        private const val MAX_IMPORT_CHARS = 64 * 1024
    }
}

