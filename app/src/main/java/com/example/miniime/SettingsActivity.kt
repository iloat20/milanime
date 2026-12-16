package com.example.miniime

import android.app.Activity
import android.os.Bundle
import android.util.TypedValue
import android.widget.LinearLayout
import android.widget.TextView

/**
 * 极简「关于」页：没有开关，只说明这个输入法的行为边界和词典状态。
 *
 * 为什么什么都不让设置：MVP 的取舍是「不提供能变味的功能」——
 * 不做震动/音效、不做简繁转换、不做联网与统计，因此也没有可关的东西。
 *
 * 入口有两个：
 * 1. 系统「输入法」设置里 MiniIME 详情页的小齿轮（服务上声明 android:settingsActivity，API 28+）
 * 2. 键盘上长按空格键（所有版本可用）
 */
class SettingsActivity : Activity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        title = getString(R.string.settings_title)

        val density = resources.displayMetrics.density
        val padding = (20 * density).toInt()

        val installed = DictInstaller.isInstalled(this)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(padding, padding, padding, padding)
        }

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

        setContentView(root)
    }

    /** 一段说明文字，段间留白 */
    private fun bodyText(text: String): TextView = TextView(this).apply {
        this.text = text
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
        setPadding(0, 0, 0, (18 * resources.displayMetrics.density).toInt())
    }
}