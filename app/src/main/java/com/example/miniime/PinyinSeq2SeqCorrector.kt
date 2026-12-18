package com.example.miniime

import android.content.Context
import android.util.Log
import org.tensorflow.lite.Interpreter
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale

/**
 * 随 APK 内置的轻量级注意力 Seq2Seq 拼音纠错模型（TFLite，完全离线）。
 *
 * - 输入：可能含错的全拼字母串（如 zhonngguo、nihoa），最长 16 字母；
 * - 输出：纠正后的拼音串（如 zhongguo、nihao），只做拼音层转录，不依赖汉字词库；
 * - 只处理「切不成合法全拼」的串，合法全拼/声母简拼交给 Rust 引擎原链路，避免误改；
 * - 模型缺失/加载失败/推理异常时静默返回 null，由现有规则纠错兜底；
 * - 不联网、不写磁盘、不记录用户输入内容。
 */
class PinyinSeq2SeqCorrector private constructor(context: Context) {
    companion object {
        private const val TAG = "MiniIME"
        private const val MODEL_ASSET = "models/pinyin_seq2seq.tflite"

        @Volatile private var instance: PinyinSeq2SeqCorrector? = null

        fun get(context: Context): PinyinSeq2SeqCorrector =
            instance ?: synchronized(this) {
                instance ?: PinyinSeq2SeqCorrector(context.applicationContext).also { instance = it }
            }
    }

    private val interpreter: Interpreter? = try {
        val bytes = context.assets.open(MODEL_ASSET).use { it.readBytes() }
        val buf = ByteBuffer.allocateDirect(bytes.size).order(ByteOrder.nativeOrder())
        buf.put(bytes)
        buf.rewind()
        Interpreter(buf, Interpreter.Options().setNumThreads(1))
    } catch (t: Throwable) {
        Log.w(TAG, "拼音纠错模型加载失败，使用规则纠错兜底", t)
        null
    }

    private val inputBuf: ByteBuffer =
        ByteBuffer.allocateDirect(PinyinSeq2SeqCodec.MAX_IN * 4).order(ByteOrder.nativeOrder())
    private val outputBuf: ByteBuffer =
        ByteBuffer.allocateDirect(PinyinSeq2SeqCodec.MAX_OUT * PinyinSeq2SeqCodec.VOCAB * 4)
            .order(ByteOrder.nativeOrder())

    /** 返回模型纠正后的拼音串；无需纠正/不可用时返回 null */
    @Synchronized
    fun correct(preedit: String): String? {
        val interp = interpreter ?: return null
        val raw = preedit.lowercase(Locale.ROOT)
        // 声母简拼（如 w's'y'w）不是错拼；合法全拼交给引擎自身排序
        if (isSingleLetterSyllables(raw)) return null
        val letters = raw.filter { it in 'a'..'z' }
        if (letters.length < 3 || letters.length > PinyinSeq2SeqCodec.MAX_IN) return null
        if (CandidateRanker.segmentCount(letters) > 0) return null
        val encoded = PinyinSeq2SeqCodec.encode(raw) ?: return null
        return try {
            inputBuf.clear()
            for (v in encoded) inputBuf.putInt(v)
            inputBuf.rewind()
            outputBuf.clear()
            interp.run(inputBuf, outputBuf)
            outputBuf.rewind()
            val n = PinyinSeq2SeqCodec.MAX_OUT * PinyinSeq2SeqCodec.VOCAB
            val logits = FloatArray(n)
            for (i in 0 until n) logits[i] = outputBuf.getFloat()
            val out = PinyinSeq2SeqCodec.decode(logits)
            if (out.length < 2 || out == letters) null else out
        } catch (t: Throwable) {
            Log.w(TAG, "拼音纠错模型推理失败", t)
            null
        }
    }

    private fun isSingleLetterSyllables(lower: String): Boolean {
        if ('\'' !in lower) return false
        var segLen = 0
        for (ch in lower) {
            if (ch == '\'') {
                if (segLen > 1) return false
                segLen = 0
            } else {
                segLen++
            }
        }
        return segLen <= 1
    }
}
