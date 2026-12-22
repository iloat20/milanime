package com.milanime

import android.content.Context
import android.content.res.AssetManager
import android.os.SystemClock
import android.util.Log
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/**
 * 词典安装器：把 assets/dict 下的运行时文件首次拷贝到 filesDir/dict，之后直接复用。
 *
 * 完成判定：filesDir/dict/.ready 文件内容等于 DATA_VERSION 且所有运行时文件存在且非空。
 * 这样只有首次启动（或换数据版本后）才会拷贝，二次启动零拷贝。
 *
 * 健壮性：
 * - 每个文件先写 .tmp，flush + fsync 落盘后再原子替换目标文件，避免断电/闪退留下半截词典；
 * - 所有运行时文件就绪后才以同样原子方式写入 .ready 标记；
 * - 标记读取失败或文件损坏时安全回退为“未安装”，下次启动重新拷贝而不会崩溃。
 */
object DictInstaller {
    private const val TAG = "milanime"

    /** 数据包版本；换数据包时这里和 Rust 侧的 DICT_CONTENT_ID 必须同步修改 */
    const val DATA_VERSION = "2.3.0"

    /** assets 下的子目录名 */
    private const val ASSET_DIR = "dict"

    /** 离线因果重排层权重（约 36 KB，VOCAB=1024；旧版缺失或版本/长度不符时由 ensureRerankModel 单独补齐，不触发整包重装） */
    private const val RERANK_FILE = "msime-rerank.bin"
    private const val RERANK_FILE_BYTES = 36_944L

    /** v0.9.96：恢复的 4.5 MiB 键盘句模型（sentence-model.safetensors），真实随包并参与词格重排；首次安装/数据版本升级时复制 */
    const val SENTENCE_MODEL_FILE = "sentence-model.safetensors"
    const val SENTENCE_MODEL_BYTES = 4_486_280L

    /** 安装完成标记文件名，内容为 DATA_VERSION */
    private const val MARKER_NAME = ".ready"

    /**
     * 拼音词典（msime-pinyin.qj）的格式与体积指纹：青简 `.qj` Dictionary v1（18,908,056 B，零拷贝 mmap）。
     * isInstalled 会核对长度与魔数，避免 DATA_VERSION 相同但内容已被替换（例如设备上残留的
     * 旧代次索引副本或实验格式索引）时跳过重装——旧 Rust 读端与新索引不匹配会导致单键候选为空。
     * 换索引资产时必须同步更新 [DATA_VERSION] 与本常量。
     */
    private const val PINYIN_INDEX_FILE = "msime-pinyin.qj"
    private const val PINYIN_INDEX_BYTES = 18_908_032L
    private const val PINYIN_INDEX_MAGIC = "QINGJIAN"

    /**
     * 运行时必须的文件（引擎要求 msime-pinyin.db 与 msime-english.db 必须在场）。
     * msime-pinyin.db 只是最小 schema 壳（约 2.3 MB），内置词条全部由 msime-pinyin.qj（青简 .qj Dictionary v1 只读 mmap 词典）提供。
     * msime-bigram.bin / msime-trigram.bin 是整句词格打分的本地语言模型（各约 12 MB），
     * 二者同时在场时整句排序与 msime 引擎一致，完全离线运行。
     */
    private val RUNTIME_FILES = listOf(
        "msime-pinyin.db",
        "msime-pinyin.qj",
        "msime-english.db",
        "msime-scowl_Copyright.txt",
        "msime-bigram.bin",
        "msime-trigram.bin",
        SENTENCE_MODEL_FILE,
        "msime-nextword.bin",
    )

    /** 词典安装目标目录：filesDir/dict */
    fun targetDir(context: Context): File = File(context.filesDir, ASSET_DIR)

    /**
     * 是否已安装且版本匹配（轻量检查，可在主线程调用；内部吞掉损坏文件的读取异常）。
     */
    fun isInstalled(context: Context): Boolean {
        val dir = targetDir(context)
        val marker = File(dir, MARKER_NAME)
        if (!marker.isFile) return false
        val markerVersion = try {
            marker.readText().trim()
        } catch (e: Exception) {
            Log.w(TAG, "读取词典标记失败，将重新安装", e)
            return false
        }
        if (markerVersion != DATA_VERSION) return false
        val filesOk = RUNTIME_FILES.all { name ->
            val f = File(dir, name)
            f.isFile && f.length() > 0L
        }
        if (!filesOk) return false
        return isPinyinIndexValid(File(dir, PINYIN_INDEX_FILE))
    }

    /** 拼音词典指纹校验：长度必须等于随包资产长度，且前 8 字节为 QINGJIAN 魔数（只读 8 字节，开销可忽略）。 */
    private fun isPinyinIndexValid(index: File): Boolean {
        if (index.length() != PINYIN_INDEX_BYTES) return false
        return try {
            val head = ByteArray(PINYIN_INDEX_MAGIC.length)
            index.inputStream().use { input ->
                var read = 0
                while (read < head.size) {
                    val n = input.read(head, read, head.size - read)
                    if (n <= 0) return false
                    read += n
                }
            }
            String(head, Charsets.US_ASCII) == PINYIN_INDEX_MAGIC
        } catch (e: Exception) {
            Log.w(TAG, "校验拼音索引失败，将重新安装", e)
            false
        }
    }

    /** 旧版已安装目录没有重排权重时，单独补齐这一小文件（不改变 .ready，不重装大词典） */
    fun ensureRerankModel(context: Context): Boolean {
        val dir = targetDir(context)
        val target = File(dir, RERANK_FILE)
        if (target.isFile && target.length() == RERANK_FILE_BYTES) return true
        if (!dir.exists() && !dir.mkdirs()) return false
        return try {
            val tmp = File(dir, "$RERANK_FILE.tmp")
            val copied = copyAssetToTmp(context.assets, RERANK_FILE, tmp)
            if (copied <= 0L || !replaceAtomically(tmp, target)) {
                tmp.delete()
                false
            } else {
                true
            }
        } catch (e: Exception) {
            Log.w(TAG, "补齐重排权重失败", e)
            false
        }
    }

    /**
     * 同步拷贝 assets/dict 到 filesDir/dict。耗时较长，调用方必须放在后台线程。
     * 每个文件先写 .tmp 并 fsync，再原子改名；全部成功后才写 .ready 标记；中途失败下次会整体重来。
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
            for (name in RUNTIME_FILES + RERANK_FILE) {
                val start = SystemClock.elapsedRealtime()
                val target = File(dir, name)
                val tmp = File(dir, "$name.tmp")
                val copied = copyAssetToTmp(assets, name, tmp)
                if (!replaceAtomically(tmp, target)) {
                    tmp.delete()
                    Log.e(TAG, "替换词典文件失败: $tmp -> $target")
                    return false
                }
                totalBytes += copied
                Log.i(
                    TAG,
                    "解压 $name -> ${target.length() / 1024} KB，用时 ${SystemClock.elapsedRealtime() - start} ms"
                )
            }
        } catch (e: Exception) {
            Log.e(TAG, "解压词典失败", e)
            return false
        }

        // 落地后再核对拼音索引指纹；不符则不写 .ready，下次启动强制重装，避免旧读端读到不匹配索引
        if (!isPinyinIndexValid(File(dir, PINYIN_INDEX_FILE))) {
            Log.e(TAG, "词典安装后拼音索引校验失败: $dir/$PINYIN_INDEX_FILE")
            return false
        }

        // 所有运行时文件就绪后，以“写临时文件 + fsync + 原子改名”方式写标记
        val markerTmp = File(dir, "$MARKER_NAME.tmp")
        try {
            writeStringSync(markerTmp, DATA_VERSION)
            if (!replaceAtomically(markerTmp, File(dir, MARKER_NAME))) {
                markerTmp.delete()
                Log.e(TAG, "写入词典标记失败")
                return false
            }
        } catch (e: Exception) {
            markerTmp.delete()
            Log.e(TAG, "写入词典标记失败", e)
            return false
        }
        cleanupOldGenerations(context)
        Log.i(
            TAG,
            "词典安装完成: ${totalBytes / 1024} KB，总用时 ${SystemClock.elapsedRealtime() - totalStart} ms"
        )
        return true
    }

    /** 数据版本升级后清掉旧代次副本，避免历史完整词库长期占用几十 MB 存储；学习日志仍在 user 目录，由引擎回放。 */
    private fun cleanupOldGenerations(context: Context) {
        val generations = File(context.filesDir, "msime/user/dictionaries")
        val children = generations.listFiles() ?: return
        for (child in children) {
            if (child.isDirectory && child.name != "dict-v${DATA_VERSION.replace('.', '_')}") {
                child.deleteRecursively()
            }
        }
    }

    private fun copyAssetToTmp(assets: AssetManager, name: String, tmp: File): Long {
        var copied = 0L
        val buf = ByteArray(64 * 1024)
        FileOutputStream(tmp).use { fos ->
            BufferedOutputStream(fos, 64 * 1024).use { out ->
                assets.open("$ASSET_DIR/$name").use { input ->
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        out.write(buf, 0, n)
                        copied += n
                    }
                }
                out.flush()
                fos.fd.sync()
            }
        }
        return copied
    }

    private fun writeStringSync(file: File, text: String) {
        FileOutputStream(file).use { fos ->
            fos.write(text.toByteArray(Charsets.UTF_8))
            fos.flush()
            fos.fd.sync()
        }
    }

    /** 同目录原子替换；极少数不支持 ATOMIC_MOVE 的文件系统降级为普通替换。 */
    private fun replaceAtomically(src: File, dst: File): Boolean {
        return try {
            try {
                Files.move(
                    src.toPath(),
                    dst.toPath(),
                    StandardCopyOption.REPLACE_EXISTING,
                    StandardCopyOption.ATOMIC_MOVE,
                )
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(src.toPath(), dst.toPath(), StandardCopyOption.REPLACE_EXISTING)
            }
            true
        } catch (e: Exception) {
            Log.w(TAG, "原子替换失败，尝试 renameTo: $src -> $dst", e)
            try {
                if (dst.exists()) dst.delete()
                src.renameTo(dst)
            } catch (_: Exception) {
                false
            }
        }
    }
}