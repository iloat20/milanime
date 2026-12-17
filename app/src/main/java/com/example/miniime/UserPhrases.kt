package com.example.miniime

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

/** 个人词库里的一条自定义词条：输入完整拼音编码后，该词会并入候选栏。 */
data class UserPhrase(val key: String, val text: String)

/**
 * 个人词库（本地 SharedPreferences，无权限、无联网）。
 * 存储为 JSON 数组：[{"key":"woshiceshi","text":"我是测试短语"}]。
 */
object UserPhrases {
    private const val FILE = "miniime_user_phrases"
    private const val KEY_ITEMS = "items"
    private const val KEY_VERSION = "version"

    /** 最多保存的自定义词条数量，避免短语表过大拖慢每次按键的引擎查表 */
    const val MAX_ITEMS = 200

    fun load(ctx: Context): MutableList<UserPhrase> {
        val raw = ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE).getString(KEY_ITEMS, null) ?: return mutableListOf()
        val list = mutableListOf<UserPhrase>()
        try {
            val arr = JSONArray(raw)
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val k = normalizeKey(o.optString("key", ""))
                val t = o.optString("text", "").trim()
                if (isValidKey(k) && isValidText(t)) list.add(UserPhrase(k, t))
            }
        } catch (_: Throwable) {
        }
        return list
    }

    fun save(ctx: Context, list: List<UserPhrase>) {
        val arr = JSONArray()
        for (p in list) {
            arr.put(JSONObject().put("key", p.key).put("text", p.text))
        }
        val sp = ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE)
        sp.edit()
            .putString(KEY_ITEMS, arr.toString())
            .putInt(KEY_VERSION, sp.getInt(KEY_VERSION, 0) + 1)
            .apply()
    }

    /** 词库版本号：每次 save 递增，输入法只在版本变化时重新读取并推送短语表 */
    fun version(ctx: Context): Int =
        ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE).getInt(KEY_VERSION, 0)

    /** 添加或覆盖同编码词条；返回 false 表示校验不通过 */
    fun add(ctx: Context, key: String, text: String): Boolean {
        val k = normalizeKey(key)
        val t = text.trim()
        if (!isValidKey(k) || !isValidText(t)) return false
        val list = load(ctx)
        val existed = list.any { it.key == k }
        if (!existed && list.size >= MAX_ITEMS) return false
        list.removeAll { it.key == k }
        list.add(0, UserPhrase(k, t))
        save(ctx, list)
        return true
    }

    fun remove(ctx: Context, key: String) {
        val list = load(ctx)
        list.removeAll { it.key == key }
        save(ctx, list)
    }

    fun clear(ctx: Context) {
        save(ctx, emptyList())
    }

    fun normalizeKey(key: String): String = key.trim().lowercase(Locale.ROOT)

    /** 编码规则与引擎一致：1..=32 个小写 ASCII 字母 */
    fun isValidKey(key: String): Boolean =
        key.length in 1..32 && key.all { it in 'a'..'z' }

    fun isValidText(text: String): Boolean =
        text.isNotEmpty() && text.length <= 64 && text.none { it.isISOControl() }
}
