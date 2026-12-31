package com.milanime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** v0.9.265 P1-3 契约：只读大资产走 APK 未压缩偏移表直接 mmap，仅 SQLite 主库落盘。 */
class DictApkMmapContractTest {
    @Test fun onlyWritableSqliteDictionaryStaysOnDisk() {
        assertTrue(DictInstaller.APK_BACKED_NAMES.contains("msime-pinyin.qj"))
        assertTrue(DictInstaller.APK_BACKED_NAMES.contains("msime-bigram.bin"))
        assertTrue(DictInstaller.APK_BACKED_NAMES.contains("msime-trigram.bin"))
        assertFalse("qwen gram 压缩后首次落盘，压缩省约 2.1 MB", DictInstaller.APK_BACKED_NAMES.contains("qwen14b-zh-hans.gram"))
        assertTrue(DictInstaller.APK_BACKED_NAMES.contains("sentence-model.safetensors"))
        assertTrue(DictInstaller.APK_BACKED_NAMES.contains("msime-rerank.bin"))
        assertFalse("nextword 压缩后首次落盘，压缩省 6.9 MB", DictInstaller.APK_BACKED_NAMES.contains("msime-nextword.bin"))
        assertFalse("contextlm 压缩后首次落盘", DictInstaller.APK_BACKED_NAMES.contains("msime-contextlm.bin"))
        assertFalse(DictInstaller.APK_BACKED_NAMES.contains("msime-pinyin.db"))
        assertEquals(5, DictInstaller.APK_BACKED_NAMES.size)
    }

    @Test fun gradleKeepsMmapAssetsUncompressed() {
        val gradle = File("../app/build.gradle.kts").readText()
        assertTrue(gradle.contains("noCompress += listOf(\"qj\", \"safetensors\", \"msime-bigram.bin\", \"msime-trigram.bin\", \"msime-rerank.bin\")"))
        val installer = File("src/main/java/com/milanime/DictInstaller.kt").readText()
        assertTrue(installer.contains("assets.openFd("))
        assertTrue(installer.contains("apk_assets.tsv"))
        assertTrue(installer.contains("verifyApkMap"))
        val rustPaths = File("../rust/vendor/msime-engine/src/paths.rs").readText()
        assertTrue(rustPaths.contains("register_apk_asset_map"))
        assertTrue(rustPaths.contains(".offset(asset.offset)"))
        assertTrue(rustPaths.contains(".len(asset.len as usize)"))
    }

    @Test fun loadersUseSharedAssetMappingHelper() {
        val root = File("../rust/vendor/msime-engine/src")
        for (path in listOf(
            "dictionary/qj_index.rs",
            "dictionary/nextword.rs",
            "dictionary/prefix_index.rs",
            "lattice/ngram.rs",
            "lattice/octagram.rs",
            "lattice/neural.rs",
        )) {
            val text = File(root, path).readText()
            assertTrue("$path 应走统一映射入口", text.contains("map_asset_or_file"))
        }
        val engine = File("../rust/src/engine.rs").readText()
        assertTrue(engine.contains("register_apk_asset_map"))
        assertTrue(engine.contains("map_asset_or_file(&resources.join(QJ_FILE))"))
        assertFalse("不再整读 22MB .qj 计算内容版本", engine.contains("std::fs::read(resources.join(QJ_FILE))"))
        val generation = File(root, "user_dictionary/generation.rs").readText()
        assertTrue(generation.contains("apk_asset_backed(name)"))
    }
}
