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

    /** 数据包版本：由 tools/lexicon/DICT_VERSION 生成到 DictManifestData，勿手工修改 */
    val DATA_VERSION: String = DictManifestData.DATA_VERSION

    /** assets 下的子目录名 */
    private const val ASSET_DIR = "dict"

    val SENTENCE_MODEL_FILE: String = DictManifestData.SENTENCE_MODEL_FILE
    private const val PINYIN_INDEX_FILE = "msime-pinyin.qj"
    private const val PINYIN_INDEX_MAGIC = "QINGJIAN"

    /** 安装完成标记文件名，内容为 DATA_VERSION */
    private const val MARKER_NAME = ".ready"

    /** v0.9.265：APK 内未压缩只读大资产的偏移表（name\tapk\toffset\tlength）。 */
    private const val APK_MAP_NAME = "apk_assets.tsv"

    /** 唯一需要写入 filesDir 的运行时词库：SQLite 需要可写工作副本。 */
    private const val MAIN_DICTIONARY_FILE = "msime-pinyin.db"

    /**
     * 已随版本退役的旧资源：v0.9.219 起不再随包携带 msime-english.db（引擎已改为可选英文库）及其 SCOWL 许可文本。
     * 升级安装时主动清掉 filesDir/dict 里的残留副本。
     */
    private val OBSOLETE_ASSET_FILES = listOf("msime-english.db", "msime-scowl_Copyright.txt")

    /**
     * 随包资产的精确体积与 SHA-256 唯一来源是 [DictManifestData]（由 tools/generate_dict_manifest.py 从
     * assets/dict + tools/lexicon/DICT_VERSION + dict_manifest.json 生成）。Rust 引擎在运行时读取
     * `dict_manifest.json` / `.qj` META 版本，不再在源码里硬编码 DICT_CONTENT_ID。
     */
    internal val RUNTIME_FINGERPRINTS: List<AssetFingerprint> = DictManifestData.RUNTIME_FINGERPRINTS
    internal val RERANK_FINGERPRINT: AssetFingerprint = DictManifestData.RERANK_FINGERPRINT
    internal val MANIFEST_FINGERPRINT: AssetFingerprint = DictManifestData.MANIFEST_FINGERPRINT
    val SENTENCE_MODEL_BYTES: Long = RUNTIME_FINGERPRINTS.first { it.name == SENTENCE_MODEL_FILE }.bytes

    /** 安装/校验涉及的完整资产集合（含清单文件本身，确保 Rust 运行时可读取版本）。 */
    internal val ALL_FINGERPRINTS: List<AssetFingerprint> = RUNTIME_FINGERPRINTS + RERANK_FINGERPRINT + MANIFEST_FINGERPRINT

    private val PINYIN_INDEX_EXPECTATION = RUNTIME_FINGERPRINTS.first { it.name == PINYIN_INDEX_FILE }

    /**
     * v0.9.265（P1-3）：除可写 SQLite 主库与清单外，其余大资产都设为 APK 未压缩资源，
     * 由 Rust 按 openFd 的 (offset, length) 直接 mmap APK 切片，不再解压到 filesDir/dict。
     */
    private val APK_DIRECT_NAMES: Set<String> = setOf(
        PINYIN_INDEX_FILE,
        "msime-bigram.bin",
        "msime-trigram.bin",
        "qwen14b-zh-hans.gram",
        "sentence-model.safetensors",
        DictManifestData.RERANK_FINGERPRINT.name,
    )
    internal val APK_BACKED_FINGERPRINTS: List<AssetFingerprint> =
        (RUNTIME_FINGERPRINTS + RERANK_FINGERPRINT).filter { it.name in APK_DIRECT_NAMES }
    internal val APK_BACKED_NAMES: List<String> = APK_BACKED_FINGERPRINTS.map { it.name }
    private val FILE_BACKED_FINGERPRINTS: List<AssetFingerprint> =
        (RUNTIME_FINGERPRINTS + MANIFEST_FINGERPRINT).filter { it.name !in APK_DIRECT_NAMES }

    /** 词典安装目标目录：filesDir/dict */
    fun targetDir(context: Context): File = File(context.filesDir, ASSET_DIR)

    /**
     * 完整校验（约 53 MB 全量 SHA-256）：.ready 版本匹配 + 全部运行时资产精确大小与 SHA-256。
     * 仅供显式完整性检查/诊断使用，禁止放入启动热路径；需要读取约 53 MB 文件，只能在后台线程调用。
     */
    fun verifyInstalled(context: Context): Boolean {
        val dir = targetDir(context)
        if (!isMarkerCurrent(dir)) return false
        if (!hasExpectedSizes(dir, FILE_BACKED_FINGERPRINTS)) return false
        if (!isPinyinIndexValidFromApk(context.assets, PINYIN_INDEX_EXPECTATION.bytes)) return false
        if (!verifyApkMap(context, dir)) return false
        if (!verifyFingerprints(dir, FILE_BACKED_FINGERPRINTS)) {
            Log.w(TAG, "本地运行时资产 SHA-256 校验失败，将重新安装")
            return false
        }
        for (fp in APK_BACKED_FINGERPRINTS) {
            if (!verifyApkAsset(context.assets, fp)) {
                Log.w(TAG, "APK 资产 SHA-256 校验失败: ${fp.name}")
                return false
            }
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
        if (!hasExpectedSizes(dir, FILE_BACKED_FINGERPRINTS)) return false
        if (!isPinyinIndexValidFromApk(context.assets, PINYIN_INDEX_EXPECTATION.bytes)) return false
        return verifyApkMap(context, dir)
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

    private fun isPinyinIndexValidFromApk(assets: AssetManager, expectedBytes: Long): Boolean {
        return try {
            assets.open("$ASSET_DIR/$PINYIN_INDEX_FILE").use { input ->
                val head = ByteArray(PINYIN_INDEX_MAGIC.length)
                var read = 0
                while (read < head.size) {
                    val n = input.read(head, read, head.size - read)
                    if (n <= 0) return false
                    read += n
                }
                String(head, Charsets.US_ASCII) == PINYIN_INDEX_MAGIC
            } && assetLength(assets, PINYIN_INDEX_FILE) == expectedBytes
        } catch (e: Exception) {
            Log.w(TAG, "校验 APK 内拼音索引失败，将重新安装", e)
            false
        }
    }

    private fun assetLength(assets: AssetManager, name: String): Long? = try {
        assets.openFd("$ASSET_DIR/$name").use { it.length }
    } catch (_: Exception) {
        null
    }

    /** 重新生成 APK 资产偏移表；openFd 失败（资源被压缩或缺失）返回 null。 */
    private fun buildApkMap(context: Context, assets: AssetManager): String? {
        val apk = File(context.applicationInfo.sourceDir).absolutePath
        if (apk.contains('\t') || apk.contains('\n')) return null
        val out = StringBuilder()
        for (fp in APK_BACKED_FINGERPRINTS) {
            try {
                assets.openFd("$ASSET_DIR/${fp.name}").use { afd ->
                    if (afd.startOffset < 0 || afd.length != fp.bytes) {
                        Log.e(TAG, "APK 资产长度不符: ${fp.name} fd=${afd.length} manifest=${fp.bytes}")
                        return null
                    }
                    out.append(fp.name).append('\t').append(apk).append('\t')
                        .append(afd.startOffset).append('\t').append(afd.length).append('\n')
                }
            } catch (e: Exception) {
                Log.e(TAG, "APK 资产未以未压缩方式打包或缺失: ${fp.name}", e)
                return null
            }
        }
        return out.toString()
    }

    /** 轻量校验：偏移表存在、条目齐全、APK 路径仍有效且每条 openFd 长度与清单一致。 */
    private fun verifyApkMap(context: Context, dir: File): Boolean {
        val map = File(dir, APK_MAP_NAME)
        if (!map.isFile) return false
        try {
            if (Files.isSymbolicLink(map.toPath())) return false
        } catch (_: Throwable) {
            return false
        }
        val entries = try {
            map.readLines().filter { it.isNotBlank() }.associate { line ->
                val parts = line.split('\t')
                if (parts.size != 4) return false
                val offset = parts[2].toLongOrNull() ?: return false
                val length = parts[3].toLongOrNull() ?: return false
                parts[0] to Triple(parts[1], offset, length)
            }
        } catch (e: Exception) {
            Log.w(TAG, "读取 APK 资产偏移表失败", e)
            return false
        }
        if (entries.size != APK_BACKED_FINGERPRINTS.size) return false
        val apkFile = File(context.applicationInfo.sourceDir)
        val apk = apkFile.absolutePath
        if (!apkFile.isFile || !apkFile.canRead()) return false
        val apkLength = apkFile.length()
        for (fp in APK_BACKED_FINGERPRINTS) {
            val (path, offset, length) = entries[fp.name] ?: return false
            if (path != apk || offset < 0 || length != fp.bytes) return false
            if (offset > Long.MAX_VALUE - length || offset + length > apkLength) return false
            if (assetLength(context.assets, fp.name) != fp.bytes) return false
        }
        return true
    }

    private fun verifyApkAsset(assets: AssetManager, fp: AssetFingerprint): Boolean {
        return try {
            val digest = MessageDigest.getInstance("SHA-256")
            var total = 0L
            val buf = ByteArray(64 * 1024)
            assets.open("$ASSET_DIR/${fp.name}").use { input ->
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    digest.update(buf, 0, n)
                    total += n
                }
            }
            if (total != fp.bytes) return false
            if (fp.name == PINYIN_INDEX_FILE && !isPinyinIndexValidFromApk(assets, fp.bytes)) return false
            val hex = digest.digest().joinToString("") { "%02x".format(it.toInt() and 0xFF) }
            hex == fp.sha256
        } catch (e: Exception) {
            Log.w(TAG, "读取 APK 资产失败: ${fp.name}", e)
            false
        }
    }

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
        // v0.9.265：新布局里重排权重也是 APK 未压缩资产，由偏移表直接 mmap，不落盘。
        if (verifyApkMap(context, dir) && assetLength(context.assets, RERANK_FINGERPRINT.name) == RERANK_FINGERPRINT.bytes) {
            return true
        }
        val target = File(dir, RERANK_FINGERPRINT.name)
        if (verifyFile(target, RERANK_FINGERPRINT)) return true
        if (!dir.exists() && !dir.mkdirs()) return false
        return try {
            val tmp = File(dir, "${RERANK_FINGERPRINT.name}.tmp")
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
        for (name in OBSOLETE_ASSET_FILES) File(dir, name).delete()

        val totalStart = SystemClock.elapsedRealtime()
        var totalBytes = 0L
        try {
            // 只落盘可写 SQLite 主库与小清单；其余大资产直接 mmap APK 未压缩切片。
            for (fp in FILE_BACKED_FINGERPRINTS) {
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
            val mapText = buildApkMap(context, assets)
            if (mapText == null) {
                Log.e(TAG, "构建 APK 资产偏移表失败: APK 内词典资产必须未压缩")
                return false
            }
            val mapTmp = File(dir, "$APK_MAP_NAME.tmp")
            writeStringSync(mapTmp, mapText)
            if (!replaceAtomically(mapTmp, File(dir, APK_MAP_NAME))) {
                mapTmp.delete()
                Log.e(TAG, "写入 APK 资产偏移表失败")
                return false
            }
        } catch (e: Exception) {
            Log.e(TAG, "解压词典失败", e)
            return false
        }

        // 落地后再全量复核大小/魔数/SHA-256（APK 资产流式读取，不落盘）；不符则不写 .ready
        if (!verifyFingerprints(dir, FILE_BACKED_FINGERPRINTS) ||
            !verifyApkMap(context, dir) ||
            APK_BACKED_FINGERPRINTS.any { !verifyApkAsset(assets, it) }
        ) {
            Log.e(TAG, "词典安装后资产完整性校验失败: $dir")
            return false
        }
        // 旧版本已解压到 filesDir/dict 或当前代次里的 APK 资产副本全部删除，释放约 60 MB。
        for (name in APK_BACKED_NAMES) File(dir, name).delete()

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
            if (!child.isDirectory) continue
            if (child.name != "dict-v${DATA_VERSION.replace('.', '_')}") {
                child.deleteRecursively()
                continue
            }
            // v0.9.265：当前代次里旧版本复制过的大资产副本也清掉；Rust 已改为直接 mmap APK。
            for (name in APK_BACKED_NAMES) File(child, name).delete()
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

    /**
     * 同目录替换：优先 ATOMIC_MOVE / REPLACE_EXISTING；极少数文件系统不接受 Java NIO 时，
     * 降级为「旧目标改名 .bak → 新文件就位 → 删除 .bak」的备份交换，不再先删目标留下空窗。
     * 新文件就位失败会立刻把 .bak 恢复回目标；即使断电，旧数据仍保留在 .bak 中可恢复。
     */
    internal fun replaceAtomically(src: File, dst: File): Boolean {
        try {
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
            return true
        } catch (e: Exception) {
            try { Log.w(TAG, "原子替换失败，尝试备份交换: $src -> $dst", e) } catch (_: Throwable) {}
        }
        val backup = File(dst.parentFile, dst.name + ".bak")
        return try {
            backup.delete()
            if (dst.exists() && !dst.renameTo(backup)) return false
            if (src.renameTo(dst)) {
                backup.delete()
                true
            } else {
                // 新文件未能就位：恢复旧目标，避免 .bak 成为孤儿或目标缺失
                if (backup.exists()) backup.renameTo(dst)
                false
            }
        } catch (_: Exception) {
            if (backup.exists() && !dst.exists()) backup.renameTo(dst)
            false
        }
    }
}