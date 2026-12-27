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
import java.security.MessageDigest

/**
 * 词典安装器：把 assets/dict 下的运行时文件首次拷贝到 filesDir/dict，之后直接复用。
 *
 * 完成判定（启动热路径）：filesDir/dict/.ready 内容等于 DATA_VERSION、全部运行时资产精确大小一致、
 * 拼音索引长度与魔数正确（[isInstalledFast]）。不再在每次启动时对约 53 MB 资产做全量 SHA-256。
 * 安装/重装流程内仍逐文件流式比对 SHA-256，并在落盘后全量复核一次；全量 [verifyInstalled] 仅供显式校验。
 *
 * 健壮性：
 * - 每个文件先写 .tmp，flush + fsync 落盘后再原子替换目标文件，避免断电/闪退留下半截词典；
 * - 拷贝时边写边算 SHA-256，与清单不一致立即失败；落地后再全量复核；
 * - 所有运行时文件就绪后才以同样原子方式写入 .ready 标记；
 * - 标记读取失败或文件损坏时安全回退为“未安装”，下次启动重新拷贝而不会崩溃。
 */
object DictInstaller {
    private const val TAG = "milanime"

    /** 数据包版本；换数据包时这里和 Rust 侧的 DICT_CONTENT_ID 必须同步修改 */
    const val DATA_VERSION = "2.4.23"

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
     * 拼音词典（msime-pinyin.qj）的格式与体积指纹：青简 `.qj` Dictionary v1（19,209,256 B，零拷贝 mmap；slot 为定点对数概率）。
     * 安装/重装与完整校验会核对精确长度、魔数与 SHA-256，避免 DATA_VERSION 相同但内容已被替换（例如设备上残留的
     * 旧代次索引副本或实验格式索引）时跳过重装——旧 Rust 读端与新索引不匹配会导致单键候选为空；启动轻量校验只核对长度/魔数。
     * 换索引资产时必须同步更新 [DATA_VERSION] 与本常量。
     */
    private const val PINYIN_INDEX_FILE = "msime-pinyin.qj"
    private const val PINYIN_INDEX_MAGIC = "QINGJIAN"

    /** 随包资产的精确体积与 SHA-256；任何一项不符都视为损坏并触发重装/重拷。 */
    internal data class AssetFingerprint(val name: String, val bytes: Long, val sha256: String)

    /**
     * 运行时必须的资产（引擎要求 msime-pinyin.db 与 msime-english.db 必须在场）。
     * msime-pinyin.db 只是最小 schema 壳（约 2.3 MB），内置词条全部由 msime-pinyin.qj（青简 .qj Dictionary v1 只读 mmap 词典）提供；
     * msime-bigram.bin / msime-trigram.bin 是整句词格打分的本地语言模型（各约 6 MB）。
     * 清单同时是大小与 SHA-256 的唯一可信来源。
     */
    internal val RUNTIME_FINGERPRINTS = listOf(
        AssetFingerprint("msime-pinyin.db", 2_338_816L, "260e63f81a0b57a3baddd10c02356ec8e0c492c635bf1c25d26f47b8c82881f7"),
        AssetFingerprint("msime-pinyin.qj", 19_209_256L, "f4368df0f6d6e2fd059a8a01a45005f8ac9b31f69f9355c3c96666bb5c47224f"),
        AssetFingerprint("msime-english.db", 28_672L, "925037df91ebf9f027ad25f9dd68501eb3135d64b053de27fd931d2e9f4b7e6b"),
        AssetFingerprint("msime-scowl_Copyright.txt", 4_028L, "586063cc4345559d5347c6cdb73fbb4d1261118bb009a03530754df004419193"),
        AssetFingerprint("msime-bigram.bin", 6_000_016L, "66dc9b78392fbc0bc9724ba43424b30d69eea8ec667875adf719d2adddcc9504"),
        AssetFingerprint("msime-trigram.bin", 6_000_016L, "8e5a6df381dd1f33721ff77bd488132b19655c4a91a39d0966241b34803c3511"),
        AssetFingerprint(SENTENCE_MODEL_FILE, SENTENCE_MODEL_BYTES, "86ac529510cb3b4968a5e6ade83ec8080f5b34a0a681e75c362accbbd387d1c1"),
        // v0.9.202：NWX1 增加「现代热词 / 常用成语」后 405,767 条 / 93,498 前词
        AssetFingerprint("msime-nextword.bin", 11_413_826L, "1f94b30ad5603b99bceb32131062c6a1113c3314dbd34184e704ee0d0dd6f029"),
        // v0.9.193：CLM1+WFQ1 轻量字符 bigram + 词库候选词频先验（离线训练，仅作上下文重排二级回退，损坏自动禁用）
        AssetFingerprint("msime-contextlm.bin", 2_069_664L, "85990a1732acc1e7db1f3c2a41a08e6ba3cea7caf5ab6031e158a7e9dd0fcf84"),
        // v0.9.186：rime-qwen-freq 蒸馏的 Rime octagram 语法模型（MIT；Darts 只读 mmap，11.4 MiB），参与整句词格搭配打分
        AssetFingerprint("qwen14b-zh-hans.gram", 11_935_788L, "386396e0d6261a752b47518b9c497d23d78b4ba3553ab5d86fbf80ece558bf1d"),
    )
    internal val RERANK_FINGERPRINT = AssetFingerprint(
        RERANK_FILE, RERANK_FILE_BYTES, "4c326243b1c04d37e037199ddbeb5506caba110ed574cb5de93bbb86212e7bee"
    )

    private val PINYIN_INDEX_EXPECTATION = RUNTIME_FINGERPRINTS.first { it.name == PINYIN_INDEX_FILE }

    /** 词典安装目标目录：filesDir/dict */
    fun targetDir(context: Context): File = File(context.filesDir, ASSET_DIR)

    /**
     * 完整校验（约 53 MB 全量 SHA-256）：.ready 版本匹配 + 全部运行时资产精确大小与 SHA-256。
     * 仅供显式完整性检查/诊断使用，禁止放入启动热路径；需要读取约 53 MB 文件，只能在后台线程调用。
     */
    fun verifyInstalled(context: Context): Boolean {
        val dir = targetDir(context)
        if (!isMarkerCurrent(dir)) return false
        if (!hasExpectedSizes(dir, RUNTIME_FINGERPRINTS)) return false
        if (!isPinyinIndexValid(File(dir, PINYIN_INDEX_FILE), PINYIN_INDEX_EXPECTATION.bytes)) return false
        if (!verifyFingerprints(dir, RUNTIME_FINGERPRINTS)) {
            Log.w(TAG, "运行时资产 SHA-256 校验失败，将重新安装")
            return false
        }
        return true
    }

    /**
     * 轻量校验（可在主线程调用，毫秒级）：版本标记 + 精确文件大小 + 拼音索引魔数，不做全量哈希。
     * 用于引擎启动、设置页状态展示与独立重置路径；资产内容完整性由安装期 SHA-256 保证。
     */
    fun isInstalledFast(context: Context): Boolean {
        val dir = targetDir(context)
        if (!isMarkerCurrent(dir)) return false
        if (!hasExpectedSizes(dir, RUNTIME_FINGERPRINTS)) return false
        return isPinyinIndexValid(File(dir, PINYIN_INDEX_FILE), PINYIN_INDEX_EXPECTATION.bytes)
    }

    private fun isMarkerCurrent(dir: File): Boolean {
        val marker = File(dir, MARKER_NAME)
        if (!marker.isFile) return false
        return try {
            marker.readText().trim() == DATA_VERSION
        } catch (e: Exception) {
            Log.w(TAG, "读取词典标记失败，将重新安装", e)
            false
        }
    }

    private fun hasExpectedSizes(dir: File, list: List<AssetFingerprint>): Boolean =
        list.all { fp -> File(dir, fp.name).let { it.isFile && it.length() == fp.bytes } }

    private fun verifyFingerprints(dir: File, list: List<AssetFingerprint>): Boolean {
        for (fp in list) {
            if (!verifyFile(File(dir, fp.name), fp)) {
                Log.w(TAG, "资产校验失败: ${fp.name}")
                return false
            }
        }
        return true
    }

    internal fun sha256Hex(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val buf = ByteArray(64 * 1024)
        file.inputStream().use { input ->
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                digest.update(buf, 0, n)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it.toInt() and 0xFF) }
    }

    private fun verifyFile(file: File, fp: AssetFingerprint): Boolean {
        if (!file.isFile || file.length() != fp.bytes) return false
        return try {
            if (fp.name == PINYIN_INDEX_FILE && !isPinyinIndexValid(file, fp.bytes)) return false
            sha256Hex(file) == fp.sha256
        } catch (e: Exception) {
            Log.w(TAG, "读取资产失败: ${fp.name}", e)
            false
        }
    }

    /** 拼音词典指纹校验：长度必须等于随包资产长度，且前 8 字节为 QINGJIAN 魔数（只读 8 字节，开销可忽略）。 */
    private fun isPinyinIndexValid(index: File, expectedBytes: Long): Boolean {
        if (index.length() != expectedBytes) return false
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

    /** 旧版已安装目录没有重排权重时，单独补齐这一小文件（不改变 .ready，不重装大词典）。后台线程调用。 */
    fun ensureRerankModel(context: Context): Boolean {
        val dir = targetDir(context)
        val target = File(dir, RERANK_FILE)
        if (verifyFile(target, RERANK_FINGERPRINT)) return true
        if (!dir.exists() && !dir.mkdirs()) return false
        return try {
            val tmp = File(dir, "$RERANK_FILE.tmp")
            val copied = copyAssetToTmp(context.assets, RERANK_FINGERPRINT, tmp)
            if (copied == null || !replaceAtomically(tmp, target)) {
                tmp.delete()
                false
            } else {
                verifyFile(target, RERANK_FINGERPRINT)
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
            for (fp in RUNTIME_FINGERPRINTS + RERANK_FINGERPRINT) {
                val start = SystemClock.elapsedRealtime()
                val target = File(dir, fp.name)
                val tmp = File(dir, "${fp.name}.tmp")
                val copied = copyAssetToTmp(assets, fp, tmp)
                if (copied == null || !replaceAtomically(tmp, target)) {
                    tmp.delete()
                    Log.e(TAG, "替换词典文件失败或哈希不符: $tmp -> $target")
                    return false
                }
                totalBytes += copied
                Log.i(
                    TAG,
                    "解压 ${fp.name} -> ${target.length() / 1024} KB，用时 ${SystemClock.elapsedRealtime() - start} ms"
                )
            }
        } catch (e: Exception) {
            Log.e(TAG, "解压词典失败", e)
            return false
        }

        // 落地后再全量复核大小/魔数/SHA-256；不符则不写 .ready，下次启动强制重装
        if (!verifyFingerprints(dir, RUNTIME_FINGERPRINTS + RERANK_FINGERPRINT)) {
            Log.e(TAG, "词典安装后资产完整性校验失败: $dir")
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

    /** 拷贝资产并流式计算 SHA-256；大小或哈希与清单不符时返回 null（不落盘为正式文件）。 */
    private fun copyAssetToTmp(assets: AssetManager, fp: AssetFingerprint, tmp: File): Long? {
        var copied = 0L
        val buf = ByteArray(64 * 1024)
        val digest = MessageDigest.getInstance("SHA-256")
        FileOutputStream(tmp).use { fos ->
            BufferedOutputStream(fos, 64 * 1024).use { out ->
                assets.open("$ASSET_DIR/${fp.name}").use { input ->
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        out.write(buf, 0, n)
                        digest.update(buf, 0, n)
                        copied += n
                    }
                }
                out.flush()
                fos.fd.sync()
            }
        }
        val hex = digest.digest().joinToString("") { "%02x".format(it.toInt() and 0xFF) }
        if (copied != fp.bytes || hex != fp.sha256) {
            Log.e(TAG, "资产哈希不符: ${fp.name} bytes=$copied/${fp.bytes} sha256=$hex")
            return null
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