package com.example.miniime

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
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
 * 键盘高度、候选显示个数、按键放大预览、重置学习数据、清空剪贴板历史，
 * 以及隐私/行为/词典说明。
 * 入口：系统「输入法」设置里 MiniIME 详情页；键盘工具栏的 ⚙ 按钮；长按空格。
 */
class SettingsActivity : Activity() {

    private lateinit var heightRow: LinearLayout
    private lateinit var candRow: LinearLayout
    private var activeDialog: AlertDialog? = null
    private var llmStatusView: TextView? = null
    private val ioWorker = java.util.concurrent.Executors.newSingleThreadExecutor { r ->
        Thread(r, "MiniIME-settings-io")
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

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        try {
            buildSettingsUi()
        } catch (t: Throwable) {
            CrashJournal.record(this, t, "SettingsActivity.onCreate")
            showFallbackError(t)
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
            setPadding(0, dp(4), 0, dp(8))
        })

        // ---- 液态玻璃预览（Vitro）----
        root.addView(sectionTitle("液态玻璃预览 · Vitro"))
        root.addView(hintText("由 Vitro 库在 Compose 中渲染的边缘折射、色散与高光（Android 13+ 完整效果，低版本自动降级）。键盘面板背景由跨窗口背景模糊负责；Android 17 QPR2（SDK 37.2）+ 的展开候选网格还会使用系统原生 View.setBackdropRenderEffect 实时模糊下方键帽，低版本自动回退实色底。"))
        // 设置页不再嵌入 ComposeView：用纯原生 View 绘制预览卡片。
        // 这样即使输入法进程的 Compose 运行时出现异常，设置页仍能独立打开并显示诊断日志。
        val vitroPreview = TextView(this).apply {
            text = "液态玻璃预览"
            gravity = Gravity.CENTER
            setTextColor(0xFFF4F4F4.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL))
            background = GradientDrawable(
                GradientDrawable.Orientation.TL_BR,
                intArrayOf(0x66FFFFFF, 0x1FFFFFFF, 0x44FFFFFF)
            ).apply {
                cornerRadius = dp(18).toFloat()
                setStroke(dp(1).coerceAtLeast(1), 0x66FFFFFF)
            }
        }
        root.addView(vitroPreview, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            dp(84)
        ).apply { topMargin = dp(6); bottomMargin = dp(8) })

        // ---- 键盘高度 ----
        root.addView(sectionTitle("键盘高度"))
        heightRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        root.addView(heightRow)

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

        // ---- 键盘外观模式 ----
        root.addView(sectionTitle("键盘外观模式"))
        root.addView(hintText("默认使用原生自绘键盘（Canvas 绘制，样式与液态玻璃一致，不依赖 View 树生命周期宿主，最稳）；「实验：Compose 渲染」是引入 Jetpack Compose 的版本，个别机型会初始化失败，失败会自动回到默认渲染。"))
        val fullSw = Switch(this).apply {
            text = "实验：用 Compose 渲染键盘（默认关闭）"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            isChecked = Prefs.fullKeyboardEnabled(this@SettingsActivity)
            setOnCheckedChangeListener { _, checked ->
                Prefs.setFullKeyboardEnabled(this@SettingsActivity, checked)
                Toast.makeText(
                    this@SettingsActivity,
                    if (checked) "已开启 Compose 渲染，重新呼出键盘生效（失败会自动回原生渲染）" else "已切回原生渲染键盘",
                    Toast.LENGTH_SHORT
                ).show()
            }
        }
        root.addView(fullSw, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(6)
            bottomMargin = dp(10)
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


}

