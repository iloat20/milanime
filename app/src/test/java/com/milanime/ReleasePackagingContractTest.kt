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
        for (name in listOf("libmilanime.so", "libmilanime_llm.so")) {
            val f = File(root, "app/src/main/jniLibs/arm64-v8a/$name")
            assertTrue("$name 必须随仓存在以支持 GitHub checkout 组装", f.isFile && f.length() > 1_000_000)
        }
        val license = File(root, "LICENSE")
        assertTrue(license.isFile)
        assertTrue(license.readText().contains("GNU GENERAL PUBLIC LICENSE"))
        val ignore = File(root, ".gitignore").readText()
        assertFalse(ignore.lines().any { it.trim() == "app/src/main/jniLibs/" })
        assertTrue(ignore.contains("keystore.properties"))
    }
}
