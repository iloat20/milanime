package com.milaniem

import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.MappedByteBuffer
import java.nio.channels.FileChannel
import java.nio.charset.StandardCharsets

/**
 * v0.9.96：英文全量 73k 长尾词的只读紧凑索引（离线由 scripts/build-english-tail-index.py 生成）。
 *
 * 文件格式（小端）：magic "MLT1" + u32 count + u32 buckets(17576)
 *   + (buckets+1) 个 u32 偏移（相对 dataStart）
 *   + 每个词记录：u8 len + len 个 ASCII 小写字节 + u32 weight。
 * 运行时只 mmap 文件并用绝对偏移读取，不把 73k 词表加载进 Kotlin 堆；按首 3 字母桶定位后
 * 扫描该桶并按权重取前 limit 个匹配，用于 Top12k 之外的后备前缀候选。
 */
class EnglishTailIndex private constructor(
    private val buffer: ByteBuffer,
    val entryCount: Int,
    val mappedBytes: Long,
) {
    data class Match(val word: String, val weight: Long)

    private val dataStart: Int = HEADER_BYTES + (BUCKET_COUNT + 1) * 4
    private val dataEnd: Int = mappedBytes.toInt()

    /** 查询 prefix（小写 ASCII，≥3 字母）在长尾索引中的匹配；结果按 weight 降序、同权重按字母序，最多 limit 个。 */
    fun prefixMatches(prefix: String, limit: Int = DEFAULT_SUPPLEMENT_LIMIT): List<Match> {
        if (limit <= 0 || prefix.length < 3 || prefix.length > MAX_WORD_LEN) return emptyList()
        for (c in prefix) if (c !in 'a'..'z') return emptyList()
        val qb = prefix.toByteArray(StandardCharsets.US_ASCII)
        val bucket = (qb[0] - 97) * 676 + (qb[1] - 97) * 26 + (qb[2] - 97)
        val start = dataStart + buffer.getInt(HEADER_BYTES + bucket * 4)
        val end = dataStart + buffer.getInt(HEADER_BYTES + (bucket + 1) * 4)
        if (start < dataStart || end < start || end > dataEnd) return emptyList()
        val best = ArrayList<Match>(limit + 1)
        var pos = start
        var scanned = 0
        while (pos < end && scanned < MAX_SCAN_RECORDS) {
            val len = buffer.get(pos).toInt() and 0xFF
            val wordStart = pos + 1
            val weightPos = wordStart + len
            if (len <= 0 || len > MAX_WORD_LEN || weightPos + 4 > end) break
            val cmp = compareWord(wordStart, len, qb)
            if (cmp == PREFIX_MATCH) {
                val weight = buffer.getInt(weightPos).toLong() and 0xFFFFFFFFL
                val bytes = ByteArray(len)
                for (k in 0 until len) bytes[k] = buffer.get(wordStart + k)
                insertBest(best, Match(String(bytes, StandardCharsets.US_ASCII), weight), limit)
            } else if (cmp > 0) {
                break
            }
            pos = weightPos + 4
            scanned++
        }
        return best
    }

    /** 返回 0=以 prefix 开头，-1=word < prefix，1=word > prefix 且不再可能匹配（可提前结束）。 */
    private fun compareWord(wordStart: Int, len: Int, qb: ByteArray): Int {
        val min = if (len < qb.size) len else qb.size
        var k = 0
        while (k < min) {
            val wb = buffer.get(wordStart + k).toInt() and 0xFF
            val q = qb[k].toInt() and 0xFF
            if (wb != q) return if (wb > q) 1 else -1
            k++
        }
        if (k == min) return if (len >= qb.size) PREFIX_MATCH else -1
        return -1
    }

    private fun insertBest(best: ArrayList<Match>, m: Match, limit: Int) {
        var at = 0
        while (at < best.size) {
            val cur = best[at]
            if (m.weight > cur.weight || (m.weight == cur.weight && m.word < cur.word)) break
            at++
        }
        if (at >= limit) return
        if (best.size < limit) best.add(m) else best.removeAt(best.size - 1)
        best.add(at, m)
    }

    companion object {
        const val FILE_NAME = "msime-english-tail.bin"
        const val MAGIC = "MLT1"
        const val BUCKET_COUNT = 26 * 26 * 26
        const val DEFAULT_SUPPLEMENT_LIMIT = 4
        const val MAX_WORD_LEN = 24
        private const val HEADER_BYTES = 12
        private const val MAX_SCAN_RECORDS = 512
        private const val PREFIX_MATCH = 0

        /** 打开并校验只读映射；损坏/缺失返回 null（英文核心 Top12k 仍正常工作）。 */
        fun open(file: File): EnglishTailIndex? {
            if (!file.isFile || file.length() < HEADER_BYTES) return null
            try {
                val size = file.length()
                val raf = RandomAccessFile(file, "r")
                val mapped: MappedByteBuffer = try {
                    raf.channel.map(FileChannel.MapMode.READ_ONLY, 0, size)
                } finally {
                    raf.close()
                }
                val buf = mapped.duplicate().order(ByteOrder.LITTLE_ENDIAN)
                val magic = ByteArray(4) { buf.get(it) }
                if (String(magic, StandardCharsets.US_ASCII) != MAGIC) return null
                val count = buf.getInt(4)
                val buckets = buf.getInt(8)
                val dirEnd = HEADER_BYTES + (BUCKET_COUNT + 1) * 4
                if (buckets != BUCKET_COUNT || count < 0 || size < dirEnd) return null
                val dataSize = (size - dirEnd).toInt()
                var prev = -1
                for (i in 0..BUCKET_COUNT) {
                    val off = buf.getInt(HEADER_BYTES + i * 4)
                    if (off < prev || off > dataSize) return null
                    prev = off
                }
                if (prev != dataSize) return null
                return EnglishTailIndex(buf, count, size)
            } catch (_: Throwable) {
                return null
            }
        }
    }
}
