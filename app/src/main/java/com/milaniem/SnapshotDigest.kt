package com.milaniem

/**
 * v0.9.98：候选快照重复应用判定用的 64 位 FNV-1a 摘要。
 * JNI 快照数组 + 影响展示结果的轻量状态（隐藏词版本、预测开关、上屏记忆、纠错缓存等）相同则
 * applySnapshot 直接返回，跳过 CandidateFilter / CandidateRanker / 配额 / 候选栏 setState 的重复工作。
 * 纯函数、无 Android 依赖，可在 JVM 单测基准中直接度量。
 */
object SnapshotDigest {
    private const val OFFSET = -3750763034362895579L // 0xcbf29ce484222325
    private const val PRIME = 1099511628211L

    fun of(s: Array<String>, offset: Int, extra: Long): Long {
        var h = OFFSET
        var i = offset
        val n = s.size
        while (i < n) {
            val str = s[i]
            var j = 0
            val len = str.length
            while (j < len) {
                h = (h xor str[j].code.toLong()) * PRIME
                j++
            }
            h = (h xor 0x1fL) * PRIME
            i++
        }
        h = (h xor extra) * PRIME
        return h
    }
}
