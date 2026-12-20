package com.milanime

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import java.io.File
import java.io.FileOutputStream

/**
 * 可选小 LLM 增强包：用户通过系统文件选择器本地导入 GGUF 模型，复制到应用私有目录。
 * 不申请存储权限、不联网、不上传；只保存本地文件名与大小。
 */
object LlmPack {
    // 兼容旧版 prefs 文件名：与 Prefs.FILE 同一份旧数据，保留 "milanime_prefs"
    private const val PREF = "milanime_prefs"
    private const val KEY_ENABLED = "llm_pack_enabled"
    private const val KEY_NAME = "llm_pack_name"
    private const val MIN_BYTES = 4L * 1024 * 1024
    private const val MAGIC = "GGUF"

    data class Info(val exists: Boolean, val valid: Boolean, val sizeBytes: Long, val name: String)

    fun modelFile(ctx: Context): File = File(File(ctx.filesDir, "llm"), "pack.gguf")

    private const val KEY_SAFETY_VERSION = "llm_safety_version"
    private const val SAFETY_VERSION = 2

    /** 导入增强包大小上限（1 GiB）：超出直接中止并清理临时文件，避免私有目录被巨型 GGUF 撑爆 */
    private const val MAX_IMPORT_BYTES = 1024L * 1024 * 1024

    /**
     * 升级安全迁移：v0.9.71–v0.9.73 曾在键盘启动路径自动绑定增强包，若旧版本留下
     * “已启用”状态，升级后仍会在每次弹出键盘时启动推理进程。迁移只把开关置为关闭，
     * 不删除已导入模型；用户确认键盘可正常启动后可在设置页重新打开。
     */
    fun applySafetyMigration(ctx: Context) {
        try {
            val sp = Prefs.prefs(ctx, PREF)
            val ver = sp.getInt(KEY_SAFETY_VERSION, 0)
            if (ver >= SAFETY_VERSION) return
            val editor = sp.edit()
            if (sp.getBoolean(KEY_ENABLED, false)) editor.putBoolean(KEY_ENABLED, false)
            editor.putInt(KEY_SAFETY_VERSION, SAFETY_VERSION)
            // 启动路径上用 apply() 异步落盘，避免主线程同步写盘触发 StrictMode/文件锁阻塞
            editor.apply()
        } catch (_: Throwable) {}
    }

    fun enabled(ctx: Context): Boolean =
        Prefs.prefs(ctx, PREF).getBoolean(KEY_ENABLED, false)

    fun setEnabled(ctx: Context, enabled: Boolean) {
        Prefs.prefs(ctx, PREF).edit().putBoolean(KEY_ENABLED, enabled).apply()
    }

    fun info(ctx: Context): Info {
        val f = modelFile(ctx)
        val sp = Prefs.prefs(ctx, PREF)
        val name = sp.getString(KEY_NAME, "") ?: ""
        if (!f.isFile) return Info(false, false, 0L, name)
        val size = f.length()
        return Info(true, size >= MIN_BYTES && hasGgufMagic(f), size, name)
    }

    fun hasValidPack(ctx: Context): Boolean = info(ctx).valid

    private fun hasGgufMagic(f: File): Boolean = try {
        val head = ByteArray(4)
        f.inputStream().use { input ->
            if (input.read(head) != 4) return false
        }
        String(head, Charsets.US_ASCII) == MAGIC
    } catch (_: Throwable) {
        false
    }

    /** 在后台线程调用：复制并校验 GGUF，原子替换旧增强包。返回 null 表示失败。 */
    fun importFromUri(ctx: Context, uri: Uri): Long? {
        val dir = File(ctx.filesDir, "llm")
        if (!dir.exists() && !dir.mkdirs()) return null
        val tmp = File(dir, "pack.gguf.tmp")
        val target = File(dir, "pack.gguf")
        return try {
            var total = 0L
            var magicOk = false
            ctx.contentResolver.openInputStream(uri)?.use { input ->
                FileOutputStream(tmp).use { out ->
                    val buf = ByteArray(256 * 1024)
                    val first = ByteArray(4)
                    var firstLen = 0
                    var oversize = false
                    while (true) {
                        val n = input.read(buf)
                        if (n <= 0) break
                        if (firstLen < 4) {
                            val take = minOf(4 - firstLen, n)
                            System.arraycopy(buf, 0, first, firstLen, take)
                            firstLen += take
                        }
                        out.write(buf, 0, n)
                        total += n
                        if (total > MAX_IMPORT_BYTES) { oversize = true; break }
                    }
                    out.fd.sync()
                    magicOk = !oversize && firstLen == 4 && String(first, Charsets.US_ASCII) == MAGIC
                }
            }
            if (!magicOk || total < MIN_BYTES) {
                tmp.delete(); return null
            }
            if (target.exists()) target.delete()
            if (!tmp.renameTo(target)) {
                tmp.delete(); return null
            }
            val display = queryDisplayName(ctx, uri) ?: target.name
            Prefs.prefs(ctx, PREF).edit()
                .putString(KEY_NAME, display.take(80))
                .apply()
            total
        } catch (_: Throwable) {
            tmp.delete()
            null
        }
    }

    fun remove(ctx: Context) {
        modelFile(ctx).delete()
        Prefs.prefs(ctx, PREF).edit()
            .putBoolean(KEY_ENABLED, false)
            .remove(KEY_NAME)
            .apply()
    }

    private fun queryDisplayName(ctx: Context, uri: Uri): String? = try {
        ctx.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst()) c.getString(0) else null
        }
    } catch (_: Throwable) {
        null
    }
}
