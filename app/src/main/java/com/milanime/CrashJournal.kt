package com.milanime

import android.content.Context
import android.os.Build
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 本地崩溃记录：仅写入应用私有目录，不联网、不上传、不申请权限。
 * 用途是在无法连接 adb 的真机上，至少能通过设置页看到最近一次 Java 崩溃原因。
 */
object CrashJournal {
    private const val FILE_NAME = "last_crash.txt"
    private const val STAGE_FILE = "last_stage.txt"

    /** 仅记录启动阶段名（绝不包含输入内容），用于定位主线程卡在初始化哪一步。 */
    fun markStage(context: Context, stage: String) {
        try {
            val line = SimpleDateFormat("HH:mm:ss", Locale.ROOT).format(Date()) + " " + stage
            File(context.applicationContext.filesDir, STAGE_FILE).writeText(line.take(300))
        } catch (_: Throwable) {}
    }

    /** 组装一份可复制的现场诊断文本（不含任何输入内容）。 */
    fun diagText(context: Context): String {
        val ctx = context.applicationContext
        val sb = StringBuilder()
        sb.appendLine("米兰键盘 现场诊断")
        sb.appendLine("version=" + runCatching {
            @Suppress("DEPRECATION")
            ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName
        }.getOrNull())
        sb.appendLine("device=" + Build.MANUFACTURER + " " + Build.MODEL + " sdk=" + Build.VERSION.SDK_INT)
        sb.appendLine("process=" + (runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) android.app.Application.getProcessName() else "?"
        }.getOrNull() ?: "?"))
        sb.appendLine("stage=" + stageLine(ctx))
        sb.appendLine("defaultIme=" + runCatching {
            android.provider.Settings.Secure.getString(ctx.contentResolver, android.provider.Settings.Secure.DEFAULT_INPUT_METHOD)
        }.getOrNull())
        sb.appendLine("nativeLoaded=" + runCatching { NativeBridge.isLoaded }.getOrNull())
        sb.appendLine("nativeError=" + runCatching { NativeBridge.loadError }.getOrNull())
        sb.appendLine("abis=" + Build.SUPPORTED_ABIS.joinToString(","))
        sb.appendLine()
        sb.append(summary(ctx))
        return sb.toString()
    }

    /** 单行启动阶段，用于键盘状态条直接展示。 */
    fun stageLine(context: Context): String = try {
        val f = File(context.applicationContext.filesDir, STAGE_FILE)
        val text = if (f.isFile) f.readText().trim() else ""
        if (text.isEmpty()) "无阶段记录" else text.take(60)
    } catch (_: Throwable) {
        "无阶段记录"
    }

    private fun stageSummary(context: Context): String = try {
        val f = File(context.applicationContext.filesDir, STAGE_FILE)
        val text = if (f.isFile) f.readText().trim() else ""
        if (text.isEmpty()) "启动阶段：暂无记录" else "最后启动阶段（仅本机）：$text"
    } catch (_: Throwable) {
        "启动阶段：暂无记录"
    }

    fun install(context: Context) {
        val app = context.applicationContext
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            try { record(app, error, "thread=" + thread.name) } catch (_: Throwable) {}
            previous?.uncaughtException(thread, error)
        }
    }

    /** 主动记录一次可恢复异常（例如初始化失败被兜底捕获时），同时尝试写到应用专属外部目录方便取回。 */
    fun record(context: Context, error: Throwable, note: String = "caught") {
        try {
            val app = context.applicationContext
            val sb = StringBuilder()
            sb.appendLine("time=" + SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.ROOT).format(Date()))
            sb.appendLine("version=" + appVersion(app))
            sb.appendLine("device=" + Build.MANUFACTURER + " " + Build.MODEL + " sdk=" + Build.VERSION.SDK_INT)
            sb.appendLine(note)
            sb.append(sanitizedStackTrace(error))
            val text = sb.toString().take(16_000)
            try { File(app.filesDir, FILE_NAME).writeText(text) } catch (_: Throwable) {}
            try {
                val ext = app.getExternalFilesDir(null)
                if (ext != null) File(ext, FILE_NAME).writeText(text)
            } catch (_: Throwable) {}
        } catch (_: Throwable) {}
    }

    /**
     * 异常摘要脱敏：只保留异常类名 + 栈帧的类/方法/文件/行号，绝不写入 [Throwable.message]，
     * 防止校验异常等消息里夹带的用户输入进入本地诊断文件或导出的 ZIP。
     */
    internal fun sanitizedStackTrace(error: Throwable): String = buildString {
        appendLine("exception=" + error.javaClass.name)
        error.stackTrace.take(8).forEach { frame ->
            append("  at ").append(frame.className).append('.').append(frame.methodName)
            if (frame.fileName != null) append('(').append(frame.fileName).append(':').append(frame.lineNumber).append(')')
            appendLine()
        }
    }

    /** 兼容旧版本已落盘、可能带异常 message 的诊断文本：导出前只保留安全行，异常头只留类名。 */
    internal fun sanitizeSummaryText(text: String): String {
        val out = ArrayList<String>()
        for (raw in text.lineSequence()) {
            val line = raw.trim()
            if (line.isEmpty()) continue
            when {
                line.startsWith("time=") || line.startsWith("version=") ||
                    line.startsWith("device=") || line.startsWith("thread=") ||
                    line.startsWith("caught") || line.startsWith("exception=") -> out.add(line)
                line.startsWith("at ") -> out.add(line)
                line.contains("Exception") || line.contains("Error") -> {
                    // 旧格式 "java.lang.IllegalStateException: 敏感消息" → 只保留冒号前的类名。
                    val name = line.substringBefore(':').substringAfterLast(' ').trim()
                    if (name.isNotEmpty()) out.add("exception=" + name)
                }
            }
            if (out.size >= 6) break
        }
        return if (out.isEmpty()) "启动诊断：暂无异常记录" else out.joinToString("\n")
    }

    private fun appVersion(context: Context): String = runCatching {
        @Suppress("DEPRECATION")
        context.applicationContext.packageManager.getPackageInfo(context.applicationContext.packageName, 0).versionName ?: "?"
    }.getOrDefault("?")

    fun summary(context: Context): String {
        val stage = stageSummary(context)
        val crash = try {
            val f = File(context.applicationContext.filesDir, FILE_NAME)
            if (!f.isFile || f.length() <= 0L) "启动诊断：暂无异常记录"
            else {
                val text = f.readText().take(4_000)
                "上次异常记录（仅本机）：\n" + sanitizeSummaryText(text)
            }
        } catch (_: Throwable) {
            "启动诊断：暂无异常记录"
        }
        return "当前版本：${appVersion(context)}\n" + stage + "\n" + crash
    }
}
