package com.milanime

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** 发布契约：CI 自动跑单测且只组装 release；原生库入库、许可证存在、release 不使用硬编码 debug 签名。 */
class ReleasePackagingContractTest {
    private val root = listOf(File("."), File("..")).map { it.canonicalFile }
        .first { File(it, "app/build.gradle.kts").exists() }

    @Test fun releaseSigningConfigIsNotHardcodedToDebug() {
        val gradle = File(root, "app/build.gradle.kts").readText()
        assertTrue(gradle.contains("signingConfigs"))
        assertTrue(gradle.contains("create(\"release\")"))
        assertTrue(gradle.contains("hasReleaseSigning"))
        assertFalse(gradle.contains("signingConfig = signingConfigs.getByName(\"debug\")"))
    }

    @Test fun ciRunsTestsAndOnlyAssemblesRelease() {
        val ci = File(root, ".github/workflows/ci.yml")
        assertTrue("CI workflow 必须存在", ci.isFile)
        val text = ci.readText()
        assertTrue(text.contains("testDebugUnitTest"))
        assertTrue(text.contains("assembleRelease"))
        assertFalse(text.contains("assembleDebug"))
        assertTrue(text.contains("check-privacy.sh"))
    }

    @Test fun nativeLibrariesAndLicenseAreTrackedArtifacts() {
        val lib = File(root, "app/src/main/jniLibs/arm64-v8a/libmilanime.so")
        assertTrue("libmilanime.so 必须随仓存在以支持 GitHub checkout 组装", lib.isFile && lib.length() > 1_000_000)
        val llmLib = File(root, "app/src/main/jniLibs/arm64-v8a/libmilanime_llm.so")
        assertFalse("小 LLM 已移除，不再打包 libmilanime_llm.so", llmLib.exists())
        val manifest = File(root, "app/src/main/AndroidManifest.xml").readText()
        assertFalse("小 LLM 已移除，Manifest 不应再声明 LlmService", manifest.contains("LlmService") || manifest.contains(":llm"))
        val license = File(root, "LICENSE")
        assertTrue(license.isFile)
        assertTrue(license.readText().contains("GNU GENERAL PUBLIC LICENSE"))
        val ignore = File(root, ".gitignore").readText()
        assertFalse(ignore.lines().any { it.trim() == "app/src/main/jniLibs/" })
        assertTrue(ignore.contains("keystore.properties"))
    }
    @Test fun lexiconIndexFingerprintAndDataVersionAreSynchronized() {
        val idx = File(root, "app/src/main/assets/dict/msime-pinyin.qj")
        assertTrue("青简 .qj 拼音词典必须存在", idx.isFile)
        val head = idx.inputStream().use { input -> ByteArray(8).also { input.read(it) } }
        assertTrue("词典魔数应为 QINGJIAN", String(head, Charsets.US_ASCII) == "QINGJIAN")
        val fp = DictInstaller.RUNTIME_FINGERPRINTS.firstOrNull { it.name == "msime-pinyin.qj" }
            ?: error("生成清单缺少 msime-pinyin.qj 指纹")
        assertTrue("资产指纹长度与随包索引不一致", fp.bytes == idx.length())
        val md = java.security.MessageDigest.getInstance("SHA-256")
        idx.inputStream().use { input ->
            val buf = ByteArray(64 * 1024)
            while (true) { val n = input.read(buf); if (n < 0) break; md.update(buf, 0, n) }
        }
        val digest = md.digest().joinToString("") { "%02x".format(it) }
        assertTrue("资产指纹 SHA-256 与随包索引不一致", fp.sha256 == digest)
        assertTrue("contentId 必须由 DATA_VERSION 派生",
            DictManifestData.CONTENT_ID == "dict-v" + DictInstaller.DATA_VERSION.replace('.', '_'))
        val manifest = File(root, "app/src/main/assets/dict/dict_manifest.json")
        assertTrue("随包清单存在", manifest.isFile)
        val manifestText = manifest.readText()
        assertTrue("清单内 data_version 与生成常量一致", manifestText.contains("\"data_version\": \"${DictInstaller.DATA_VERSION}\""))
        assertTrue("清单内 content_id 与生成常量一致", manifestText.contains("\"content_id\": \"${DictManifestData.CONTENT_ID}\""))
        val engine = File(root, "rust/src/engine.rs").readText()
        assertFalse("Rust 不再硬编码 DICT_CONTENT_ID", engine.contains("DICT_CONTENT_ID"))
        assertTrue("Rust 从 .qj META 派生运行时代次", engine.contains("runtime_dict_content_id") && engine.contains("META"))
    }

}
