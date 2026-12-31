package com.milanime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** v0.9.255 多 ABI 契约：三份预编译库与源码指纹、构建脚本、校验/隐私门禁必须一致。 */
class MultiAbiPackagingContractTest {
    private val root = listOf(File("."), File("..")).map { it.canonicalFile }
        .first { File(it, "app/build.gradle.kts").exists() }
    private val abis = listOf("arm64-v8a", "armeabi-v7a", "x86_64")

    @Test fun gradleAndBuildScriptCoverAllThreeAbis() {
        val gradle = File(root, "app/build.gradle.kts").readText()
        assertTrue(
            "abiFilters 必须声明三 ABI",
            gradle.contains("abiFilters.addAll(listOf(\"arm64-v8a\", \"armeabi-v7a\", \"x86_64\"))")
        )
        val build = File(root, "scripts/build-rust.sh").readText()
        for (abi in abis) assertTrue("build-rust.sh 缺少 $abi", build.contains(abi))
        assertTrue("build-rust.sh 必须显式传 minSdk", build.contains("-P \"\$MIN_SDK\""))
        val verifySh = File(root, "scripts/verify-rust-lib.sh").readText()
        val verifyPy = File(root, "scripts/verify-rust-lib.py").readText()
        val privacy = File(root, "scripts/check-privacy.sh").readText()
        for (abi in abis) {
            assertTrue("verify-rust-lib.sh 缺少 $abi", verifySh.contains(abi))
            assertTrue("verify-rust-lib.py 缺少 $abi", verifyPy.contains(abi))
            assertTrue("check-privacy.sh 缺少 $abi", privacy.contains(abi))
        }
    }

    @Test fun librariesAndStampsMatchSameRustSourceFingerprint() {
        val fingerprints = mutableSetOf<String>()
        for (abi in abis) {
            val lib = File(root, "app/src/main/jniLibs/$abi/libmilanime.so")
            assertTrue("$abi/libmilanime.so 必须随仓存在", lib.isFile && lib.length() > 1_000_000)
            val stamp = File(root, "app/src/main/jniLibs/$abi/libmilanime.so.rust-stamp")
            assertTrue("$abi 缺少 .rust-stamp", stamp.isFile)
            val fields = stamp.readLines().filter { "=" in it }
                .associate { it.substringBefore("=") to it.substringAfter("=") }
            assertEquals("stamp 大小应与文件一致: $abi", lib.length().toString(), fields["lib_bytes"])
            val fp = fields["rust_source_sha256"].orEmpty()
            assertTrue("stamp 缺少源码指纹: $abi", fp.length == 64)
            fingerprints += fp
        }
        assertEquals("三份库必须来自同一份 Rust 源码指纹", 1, fingerprints.size)
    }
}
