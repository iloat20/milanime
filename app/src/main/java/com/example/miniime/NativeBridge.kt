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

    /**
     * 后台准备运行目录：只做词典代次复制、日志回放与索引准备（可在线程池执行，不持有引擎）。
     * 让后续主线程 init 只走已就绪代次的快速路径，避免首启主线程长时间文件 IO。
     */
    external fun prepare(dictDir: String): Boolean

    /** 初始化引擎，dictDir 为词典目录绝对路径；成功返回 true */
    external fun init(dictDir: String): Boolean

    /**
     * 一次 JNI 调用完成「按键 + 取快照」，返回打包数组：
     * [composing("1"/"0"), preedit, prediction("1"/"0"), 候选...]。
     */
    external fun pushKeySnapshot(key: String): Array<String>

    /**
     * 滑行输入批量推入多个小写字母（整串只取一次显示快照），返回格式同 pushKeySnapshot。
     */
    external fun pushSequenceSnapshot(keys: String): Array<String>

    /** 只读当前快照，格式同 pushKeySnapshot 的返回值（select / reset 后刷新候选栏用） */
    external fun snapshot(): Array<String>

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

    /** 补充接口（阶段 11）：临时开关联想，英文模式下关掉，切回中文再打开 */
    external fun setPredictionAllowed(allowed: Boolean)

    /** 整句联想上下文：把最近上屏的文字交给引擎做神经重排（模型缺失时引擎自动降级） */
    external fun setRescoringContext(context: String)

    /**
     * 开关本地神经整句重排（4M int8 模型，完全离线）。需要重建引擎会话；
     * 引擎尚未 init 时只记录偏好。
     */
    external fun setNeuralRerankEnabled(enabled: Boolean): Boolean

    /** 个人词库：写入「拼音编码 → 词语/短语」列表，输入完整编码时并入候选；成功返回 true */
    external fun setUserPhrases(keys: Array<String>, texts: Array<String>): Boolean

    /** 学习库超过 20 万条或 20MB 时清理旧记录并重建会话；返回删除行数，0 未超限，-1 重建失败 */
    external fun pruneLearning(): Long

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