package com.example.miniime

import android.content.Context
import org.json.JSONArray

/**
 * 剪贴板历史（本地 SharedPreferences 持久化，最多 30 条，自动去重，最新的在最前）。
 * 不需要任何权限：输入法窗口有焦点时可以读系统剪贴板。
 */
object ClipboardStore {
    private const val PREFS = "miniime_clipboard"
    private const val KEY = "items"
    private const val MAX = 30

    /** 每次写入递增：输入法服务据此发现设置页/其他入口已修改历史，及时重载内存副本 */
    @Volatile
    var generation: Int = 0
        private set

    fun load(context: Context): MutableList<String> {
        val out = ArrayList<String>()
        try {
            val raw = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY, null)
            if (!raw.isNullOrEmpty()) {
                val arr = JSONArray(raw)
                for (i in 0 until arr.length()) {
                    val s = arr.optString(i, "")
                    if (s.isNotEmpty()) out.add(s)
                }
            }
        } catch (_: Throwable) {
        }
        return out
    }

    fun save(context: Context, items: List<String>) {
        try {
            val arr = JSONArray()
            for (s in items.take(MAX)) arr.put(s)
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .putString(KEY, arr.toString()).apply()
            generation++
        } catch (_: Throwable) {
        }
    }

    /** 加入一条：已存在则移到最前，超出 30 条裁掉末尾。返回是否有变化 */
    fun add(items: MutableList<String>, text: String): Boolean {
        val t = text.trim()
        if (t.isEmpty()) return false
        // 已是最新一条时不重排、不写盘：每次弹出键盘都会 captureClipboard，避免无谓的 SharedPreferences 写入
        if (items.firstOrNull() == t) return false
        items.remove(t)
        items.add(0, t)
        while (items.size > MAX) items.removeAt(items.size - 1)
        return true
    }
}