package com.example.miniime

import android.content.Context
import android.os.SystemClock
import android.util.Log
import java.io.File
import java.io.IOException

/**
 * 词典安装器：把 assets/dict 下的运行时文件首次拷贝到 filesDir/dict，之后直接复用。
 *
 * 完成判定：filesDir/dict/.ready 文件内容等于 DATA_VERSION 且所有运行时文件存在。
 * 这样只有首次启动（或换数据版本后）才会拷贝，二次启动零拷贝。
 */
object DictInstaller {
    private const val TAG = "MiniIME"

    /** 数据包版本；换数据包时这里和 Rust 侧的 DICT_CONTENT_ID 必须同步修改 */
    const val DATA_VERSION = "2.0.44"

    /** assets 下的子目录名 */
    private const val ASSET_DIR = "dict"

    /** 安装完成标记文件名，内容为 DATA_VERSION */
    private const val MARKER_NAME = ".ready"

    /**
     * 运行时必须的文件（引擎要求 msime-pinyin.db 与 msime-english.db 必须在场）。
     * msime-bigram.bin / msime-trigram.bin 是整句词格打分的本地语言模型（各约 12 MB），
     * 二者同时在场时整句排序与 msime 引擎一致，完全离线运行。
     */
    private val RUNTIME_FILES = listOf(
        "msime-pinyin.db",
        "msime-english.db",
        "msime-scowl_Copyright.txt",
        "msime-bigram.bin",
        "msime-trigram.bin",
    )

    /** 词典安装目标目录：filesDir/dict */
    fun targetDir(context: Context): File = File(context.filesDir, ASSET_DIR)

    /** 是否已安装且版本匹配（轻量检查，可在主线程调用） */
    fun isInstalled(context: Context): Boolean {
        val dir = targetDir(context)
        val marker = File(dir, MARKER_NAME)
        if (!marker.isFile || marker.readText().trim() != DATA_VERSION) return false
        return RUNTIME_FILES.all { File(dir, it).isFile }
    }

    /**
     * 同步拷贝 assets/dict 到 filesDir/dict。耗时较长，调用方必须放在后台线程。
     * 每个文件先写 .tmp 再改名，全部成功后才写 .ready 标记；中途失败下次会整体重来。
     */
    fun install(context: Context): Boolean {
        val dir = targetDir(context)
        if (!dir.exists() && !dir.mkdirs()) {
            Log.e(TAG, "创建词典目录失败: $dir")
            return false
        }

        val assets = context.assets
        // 先删旧标记：中途失败时下次启动会重新安装
        File(dir, MARKER_NAME).delete()

        val totalStart = SystemClock.elapsedRealtime()
        var totalBytes = 0L
        try {
            for (name in RUNTIME_FILES) {
                val start = SystemClock.elapsedRealtime()
                val target = File(dir, name)
                val tmp = File(dir, "$name.tmp")
                assets.open("$ASSET_DIR/$name").use { input ->
                    tmp.outputStream().buffered(64 * 1024).use { output ->
                        val buf = ByteArray(64 * 1024)
                        while (true) {
                            val n = input.read(buf)
                            if (n < 0) break
                            output.write(buf, 0, n)
                            totalBytes += n
                        }
                    }
                }
                if (!tmp.renameTo(target)) {
                    tmp.delete()
                    Log.e(TAG, "重命名失败: $tmp -> $target")
                    return false
                }
                Log.i(
                    TAG,
                    "解压 $name -> ${target.length() / 1024} KB，用时 ${SystemClock.elapsedRealtime() - start} ms"
                )
            }
        } catch (e: IOException) {
            Log.e(TAG, "解压词典失败", e)
            return false
        }

        // 所有运行时文件就绪后才写标记
        File(dir, MARKER_NAME).writeText(DATA_VERSION)
        Log.i(
            TAG,
            "词典安装完成: ${totalBytes / 1024} KB，总用时 ${SystemClock.elapsedRealtime() - totalStart} ms"
        )
        return true
    }
}