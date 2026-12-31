package com.milanime

import java.io.File
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/**
 * 运行时词库代次去重（v0.9.254）：
 * vendor 引擎会在 filesDir/msime/user/dictionaries/<content_id>/ 里按“代次副本”再复制一份
 * 只读索引/模型（.qj、nextword、bigram、trigram，合计 45,441,101 B / 43.3 MiB），而这些文件安装后永不被写入。
 * Android 安装时先由 Rust 准备好代次目录，这里把代次目录中的这些只读副本替换为指向
 * filesDir/dict 原始文件的硬链接：内容、大小、路径语义完全不变，省掉一份 45.4MB 的重复存储。
 * 硬链接不可用（跨文件系统/ROM 限制）时保持原副本并静默跳过，不影响启动。
 */
object GenerationLinker {
    internal val LINKABLE_FILES = listOf(
        "msime-pinyin.qj",
        "msime-nextword.bin",
        "msime-bigram.bin",
        "msime-trigram.bin",
    )

    internal fun generationDir(filesDir: File, contentId: String = DictManifestData.CONTENT_ID): File =
        File(filesDir, "msime/user/dictionaries/$contentId")

    /**
     * 把代次目录里的只读副本改成指向 dict 源文件的硬链接；返回本次新建立的硬链接数量。
     * 已链接、文件缺失或系统不支持硬链接时跳过，可在每次启动安全重复调用。
     */
    fun linkImmutableCopies(filesDir: File, contentId: String = DictManifestData.CONTENT_ID): Int {
        val sourceDir = File(filesDir, "dict")
        val genDir = generationDir(filesDir, contentId)
        if (!genDir.isDirectory) return 0
        var linked = 0
        for (name in LINKABLE_FILES) {
            val source = File(sourceDir, name)
            val target = File(genDir, name)
            if (!source.isFile || !target.isFile) continue
            if (sameFile(source, target)) continue
            val tmp = File(genDir, "$name.linked.tmp")
            try {
                tmp.delete()
                try {
                    Files.createLink(tmp.toPath(), source.toPath())
                } catch (_: Throwable) {
                    // 某些文件系统/ROM 不支持硬链接：放弃本次替换，保留原代次副本
                    tmp.delete()
                    continue
                }
                try {
                    Files.move(
                        tmp.toPath(), target.toPath(),
                        StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE
                    )
                } catch (_: AtomicMoveNotSupportedException) {
                    Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
                }
                linked++
            } catch (_: Throwable) {
                try { tmp.delete() } catch (_: Throwable) {}
            }
        }
        return linked
    }

    internal fun sameFile(a: File, b: File): Boolean = try {
        Files.isSameFile(a.toPath(), b.toPath())
    } catch (_: Throwable) {
        false
    }
}
