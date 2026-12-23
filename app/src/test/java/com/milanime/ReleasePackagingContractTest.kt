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
        val installer = File(root, "app/src/main/java/com/milanime/DictInstaller.kt").readText()
        val fp = Regex("AssetFingerprint\\(\\s*\"msime-pinyin\\.qj\",\\s*([0-9_]+)L,\\s*\"([0-9a-f]{64})\"\\s*\\)").find(installer)
            ?: error("DictInstaller 缺少 msime-pinyin.qj 指纹")
        val expectedBytes = fp.groupValues[1].replace("_", "").toLong()
        assertTrue("资产指纹长度与随包索引不一致", expectedBytes == idx.length())
        val md = java.security.MessageDigest.getInstance("SHA-256")
        idx.inputStream().use { input ->
            val buf = ByteArray(64 * 1024)
            while (true) { val n = input.read(buf); if (n < 0) break; md.update(buf, 0, n) }
        }
        val digest = md.digest().joinToString("") { "%02x".format(it) }
        assertTrue("资产指纹 SHA-256 与随包索引不一致", fp.groupValues[2] == digest)
        val version = Regex("DATA_VERSION = \"([^\"]+)\"").find(installer)!!.groupValues[1]
        val rust = File(root, "rust/src/engine.rs").readText()
        assertTrue("Rust DICT_CONTENT_ID 必须与 DATA_VERSION 同步", rust.contains("DICT_CONTENT_ID: &str = \"dict-v${version.replace('.', '_')}\""))
    }

}
