package com.milanime

import android.content.Context
import android.content.res.AssetManager
import java.io.File
import java.io.FileOutputStream

/**
 * 将打包在 assets/phono 的 PhonoP2C 模型（beta01-rvq96-r3，CC BY-NC 4.0）首次使用时解包到应用私有目录；
 * phono-core 需要真实文件路径（含 manifest.json 的目录），不能直接读 APK 压缩资产。
 */
object PhonoInstaller {
    private const val ASSET_ROOT = "phono"
    private const val MODEL_ID = "beta01-rvq96-r3"
    private const val MARKER = ".installed"

    @Synchronized
    fun ensureModel(context: Context): File? {
        val dest = File(File(context.filesDir, "phono"), MODEL_ID)
        if (isComplete(dest)) return dest
        return try {
            if (dest.exists()) dest.deleteRecursively()
            dest.mkdirs()
            if (!copyAssetDir(context.assets, ASSET_ROOT, dest)) {
                dest.deleteRecursively()
                return null
            }
            if (!isComplete(dest)) {
                dest.deleteRecursively()
                return null
            }
            File(dest, MARKER).writeText(MODEL_ID)
            dest
        } catch (_: Throwable) {
            dest.deleteRecursively()
            null
        }
    }

    private fun isComplete(dest: File): Boolean =
        File(dest, MARKER).isFile &&
            File(dest, "manifest.json").isFile &&
            File(dest, "bins/pre_model.pte").isFile &&
            File(dest, "bins/post_model.pte").isFile &&
            File(dest, "bins/term_encoder.pte").isFile

    private fun copyAssetDir(am: AssetManager, src: String, dst: File): Boolean {
        val children = try { am.list(src) } catch (_: Throwable) { null } ?: return false
        if (children.isEmpty()) {
            // AssetManager.list 对普通文件返回空数组；空目录也返回空数组，按文件处理失败即视为不存在
            return try {
                dst.parentFile?.mkdirs()
                am.open(src).use { input ->
                    FileOutputStream(dst).use { output -> input.copyTo(output, 64 * 1024) }
                }
                true
            } catch (_: Throwable) {
                false
            }
        }
        if (!dst.exists() && !dst.mkdirs()) return false
        for (name in children) {
            val childSrc = "$src/$name"
            val childDst = File(dst, name)
            // 目录会返回非空 children；文件走空列表分支复制；这里不提前判断类型
            val sub = try { am.list(childSrc) } catch (_: Throwable) { null }
            if (!sub.isNullOrEmpty()) {
                if (!copyAssetDir(am, childSrc, childDst)) return false
            } else {
                if (!copyFileAsset(am, childSrc, childDst)) return false
            }
        }
        return true
    }

    private fun copyFileAsset(am: AssetManager, src: String, dst: File): Boolean =
        try {
            dst.parentFile?.mkdirs()
            am.open(src).use { input ->
                FileOutputStream(dst).use { output -> input.copyTo(output, 64 * 1024) }
            }
            true
        } catch (_: Throwable) {
            false
        }
}
