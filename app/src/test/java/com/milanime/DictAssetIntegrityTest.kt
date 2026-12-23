package com.milanime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.security.MessageDigest

/** 词库/模型资产完整性：随包文件必须与 DictInstaller 内的大小 + SHA-256 清单逐项一致。 */
class DictAssetIntegrityTest {
    private fun sha256(file: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buf = ByteArray(64 * 1024)
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                md.update(buf, 0, n)
            }
        }
        return md.digest().joinToString("") { "%02x".format(it.toInt() and 0xFF) }
    }

    @Test fun everyRuntimeAssetMatchesFingerprint() {
        val all = DictInstaller.RUNTIME_FINGERPRINTS + DictInstaller.RERANK_FINGERPRINT
        for (fp in all) {
            val f = File("src/main/assets/dict/${fp.name}")
            assertTrue("缺少随包资产 ${fp.name}", f.isFile)
            assertEquals("资产大小漂移: ${fp.name}", fp.bytes, f.length())
            assertEquals("资产 SHA-256 漂移: ${fp.name}", fp.sha256, sha256(f))
        }
    }

    @Test fun fingerprintManifestCoversAllDictAssets() {
        val all = (DictInstaller.RUNTIME_FINGERPRINTS + DictInstaller.RERANK_FINGERPRINT).map { it.name }.toSet()
        val onDisk = File("src/main/assets/dict").listFiles()?.filter { it.isFile }?.map { it.name }?.toSet() ?: emptySet()
        assertEquals("assets/dict 与校验清单必须一一对应", onDisk, all)
    }
}