package com.example.miniime

import android.util.Log

/**
 * JNI 声明与动态库加载。
 * 边界约定：只传 UTF-8 字符串和字符串数组，不传复杂对象。
 * 方法名对应 Rust 导出的 Java_com_example_miniime_NativeBridge_<方法名>。
 */
object NativeBridge {
    private const val TAG = "MiniIME"
    private const val LIB_NAME = "miniime"

    /** 动态库是否加载成功；失败时调用方应跳过 native 调用，避免输入法崩溃 */
    val isLoaded: Boolean = try {
        System.loadLibrary(LIB_NAME)
        Log.i(TAG, "loadLibrary lib$LIB_NAME.so ok")
        true
    } catch (t: Throwable) {
        Log.e(TAG, "loadLibrary lib$LIB_NAME.so failed", t)
        false
    }

    /** 初始化引擎，dictDir 为词典目录绝对路径；成功返回 true */
    external fun init(dictDir: String): Boolean

    /** 推入一个按键（小写字母 "a".."z"、" " 或 "backspace"），返回候选数组 */
    external fun pushKey(key: String): Array<String>

    /**
     * 一次 JNI 调用完成「按键 + 取快照」，返回打包数组：
     * [composing("1"/"0"), preedit, prediction("1"/"0"), 候选...]。
     * 替代 pushKey + isComposing + preedit + candidates 的 4 次往返与 4 次 display_snapshot。
     */
    external fun pushKeySnapshot(key: String): Array<String>

    /** 只读当前快照，格式同 pushKeySnapshot 的返回值（select / reset 后刷新候选栏用） */
    external fun snapshot(): Array<String>

    /** 选中第 index 个候选，返回要上屏的文本；无上屏内容时返回空串 */
    external fun select(index: Int): String

    /**
     * 一次 JNI 完成「选中候选 + 取选后快照」，返回打包数组：
     * [上屏文本, composing("1"/"0"), preedit, prediction("1"/"0"), 候选...]。
     * 替代 select + snapshot 两次往返，点击候选上屏更跟手。
     */
    external fun selectSnapshot(index: Int): Array<String>

    /**
     * 从个人词库删除第 index 个候选并返回 [handled("1"/"0"), composing, preedit, prediction, 候选...]。
     * 引擎不处理单字/联想词时 handled=0，由上层做本地隐藏兜底。
     */
    external fun removeCandidateSnapshot(index: Int): Array<String>

    /** 清空组合状态 */
    external fun reset()

    /** 当前是否处于组合中 */
    external fun isComposing(): Boolean

    /**
     * 补充接口（阶段 11）：当前候选栏是否是「联想（下一词预测）」态。
     * 联想态下 preedit 为空、candidates 非空，用来和 isComposing() 互补判断候选栏要不要显示。
     */
    external fun isPrediction(): Boolean

    /** 补充接口（阶段 11）：临时开关联想，英文模式下关掉，切回中文再打开 */
    external fun setPredictionAllowed(allowed: Boolean)

    /**
     * 补充接口（阶段 6）：只读当前候选快照，不改变引擎状态。
     * 用于 select 之后刷新候选栏（引擎可能只吃掉候选覆盖的那段字母，剩余字母继续组字）。
     */
    external fun candidates(): Array<String>

    /** 补充接口（阶段 6）：返回当前正在组字的拼音串，无组字时返回空串 */
    external fun preedit(): String

    /** 整句联想上下文：把最近上屏的文字交给引擎做神经重排（模型缺失时引擎自动降级） */
    external fun setRescoringContext(context: String)

    /** 个人词库：写入「拼音编码 → 词语/短语」列表，输入完整编码时并入候选；成功返回 true */
    external fun setUserPhrases(keys: Array<String>, texts: Array<String>): Boolean

    /** 重置学习数据（个人词频、联想 ngram 等）并重建会话；成功返回 true */
    external fun resetLearning(): Boolean

    /**
     * 临时开关学习（密码等敏感输入框关闭，普通输入框恢复）。
     * 引擎会重建会话并自动恢复个人短语表；返回最终是否成功处于目标状态。
     */
    external fun setLearningEnabled(enabled: Boolean): Boolean

    /**
     * 补充接口：释放引擎资源（写完学习日志、停掉后台写线程）。
     * 在 ImeService.onDestroy 时调用；无参数无返回值，不改变“只传字符串和字符串数组”的边界约定。
     */
    external fun shutdown()
}