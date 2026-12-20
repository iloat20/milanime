package com.milaniem

import java.io.File
import java.util.Locale

/**
 * 「学习数据占用」口径（纯 Kotlin，可 JVM 单测）。
 *
 * msime-engine 的 `filesDir/msime/user` 目录里混放两类东西：
 * 1. 真正的学习数据（用户产物）：`msime_user.db` 学习日志/个人词频/联想（及其 -wal/-shm/-journal），
 *    `translation-glosses.db` 学习到的释义，以及重置过程中产生的 `.msime_user.db.*` 临时备份；
 * 2. 引擎运行必需的**词库工作副本**：`user/dictionaries/<content_id>/` 代次目录（整份词典复制 + n-gram 表，
 *    约 60–70MB），重启/重置学习数据都不会消失，下次 init 又会重建。
 *
 * 旧版统计把整个 `user/` 递归求和，于是把词库工作副本误报成「学习数据 60 多 MB，体积偏大建议重置」。
 * 这里只统计第 1 类，词库副本单独计量、只做说明不计入告警。
 */
object LearningStorage {
    /** 词库工作副本子目录名（不计入学习数据） */
    const val DICT_COPY_DIR = "dictionaries"

    /** 真实学习数据超过该体积才提示「体积偏大」（20 MB；对应约 20 万条学习记录量级） */
    const val WARN_BYTES = 20L * 1024L * 1024L

    data class Usage(val learningBytes: Long, val dictCopyBytes: Long, val otherBytes: Long)

    /** 是否是学习数据文件（含 SQLite 伴生文件与重置临时备份） */
    fun isLearningFile(name: String): Boolean {
        if (name.startsWith("msime_user.db")) return true
        if (name.startsWith(".msime_user.db.")) return true
        if (name.startsWith("translation-glosses.db")) return true
        if (name.startsWith(".translation-glosses.db.")) return true
        return false
    }

    /** 统计 `msime/user` 目录：学习数据 / 词库工作副本 / 其它 三类字节数 */
    fun measure(userDir: File): Usage {
        var learning = 0L
        var dictCopy = 0L
        var other = 0L
        try {
            if (!userDir.exists()) return Usage(0L, 0L, 0L)
            val children = userDir.listFiles() ?: return Usage(0L, 0L, 0L)
            for (f in children) {
                if (f.isDirectory) {
                    if (f.name == DICT_COPY_DIR) dictCopy += dirBytes(f) else other += dirBytes(f)
                } else {
                    val len = f.length()
                    if (isLearningFile(f.name)) learning += len else other += len
                }
            }
        } catch (_: Throwable) {
        }
        return Usage(learning, dictCopy, other)
    }

    private fun dirBytes(dir: File): Long {
        var sum = 0L
        try {
            dir.walkTopDown().forEach { f -> if (f.isFile) sum += f.length() }
        } catch (_: Throwable) {
        }
        return sum
    }

    /** 设置页展示文案：只按真实学习数据判断是否告警；词库工作副本只用小字说明 */
    fun describe(usage: Usage): String {
        val sb = StringBuilder()
        sb.append(if (usage.learningBytes >= 1024L * 1024L) {
            String.format(Locale.ROOT, "学习数据占用：%.2f MB", usage.learningBytes / 1048576f)
        } else {
            String.format(Locale.ROOT, "学习数据占用：%.1f KB", usage.learningBytes / 1024f)
        })
        if (usage.learningBytes >= WARN_BYTES) {
            sb.append("（体积偏大，建议重置学习数据）")
        }
        if (usage.dictCopyBytes > 0L) {
            sb.append(String.format(
                Locale.ROOT,
                "\n不含约 %.1f MB 的词库工作副本（引擎运行必需，重置学习数据不会删除）",
                usage.dictCopyBytes / 1048576f
            ))
        }
        return sb.toString()
    }
}