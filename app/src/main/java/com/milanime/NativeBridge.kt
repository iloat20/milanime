package com.milanime

import android.util.Log

/**
 * JNI 声明与动态库加载。
 * 边界约定：只传 UTF-8 字符串和字符串数组，不传复杂对象。
 * 方法名对应 Rust 导出的 Java_com_milanime_NativeBridge_<方法名>。
 */
object NativeBridge {
    private const val TAG = "milanime"
    private const val LIB_NAME = "milanime"

    /** 动态库是否加载成功；失败时调用方应跳过 native 调用，避免输入法崩溃 */
    val isLoaded: Boolean
    /** 加载失败的原因（成功时为 null）：写进「复制现场诊断」，无 adb 也能看到真实错误 */
    val loadError: String?

    init {
        var ok = false
        var err: String? = null
        try {
            System.loadLibrary(LIB_NAME)
            Log.i(TAG, "loadLibrary lib$LIB_NAME.so ok")
            ok = true
        } catch (t: Throwable) {
            // UnsatisfiedLinkError / ExceptionInInitializerError 都在这里吃掉：
            // 全类静态初始化一旦抛错，会把整个输入法进程带走（键盘再也弹不出来）。
            err = t.javaClass.simpleName + ": " + (t.message ?: "")
            Log.e(TAG, "loadLibrary lib$LIB_NAME.so failed", t)
        }
        isLoaded = ok
        loadError = err
    }

    /**
     * 后台准备运行目录：只做词典代次复制、日志回放与索引准备（可在线程池执行，不持有引擎）。
     * 让后续主线程 init 只走已就绪代次的快速路径，避免首启主线程长时间文件 IO。
     */
    external fun prepare(dictDir: String): Boolean

    /** 初始化引擎，dictDir 为词典目录绝对路径；成功返回 true */
    external fun init(dictDir: String): Boolean

    /**
     * 一次 JNI 调用完成「按键 + 取快照」，返回打包数组（v0.9.101）：
     * [composing("1"/"0"), preedit, prediction("1"/"0"), sources("012..."), 候选...]。
     * 来源标签合并为单串、候选为干净词面，Kotlin 侧不再逐候选 substring 解析。
     */
    external fun pushKeySnapshot(key: String): Array<String>

    /**
     * 滑行输入批量推入多个小写字母（整串只取一次显示快照），返回格式同 pushKeySnapshot。
     */
    external fun pushSequenceSnapshot(keys: String): Array<String>

    /** 只读当前快照，格式同 pushKeySnapshot 的返回值（select / reset 后刷新候选栏用） */
    external fun snapshot(): Array<String>

    /**
     * 一次 JNI 完成「选中候选 + 取选后快照」，返回打包数组（v0.9.101）：
     * [上屏文本, composing("1"/"0"), preedit, prediction("1"/"0"), sources("012..."), 候选...]。
     * 替代 select + snapshot 两次往返，点击候选上屏更跟手。
     */
    external fun selectSnapshot(index: Int): Array<String>

    /**
     * 上下文感知拼音纠错探测：传入空格分隔的小写纠错候选串，返回 [胜出纠错串, 候选词...]。
     * 引擎会在当前会话临时试算各纠错串（含上下文/学习排序）并恢复原组字；无可用纠错返回空数组。
     */
    external fun probeCorrections(variants: String): Array<String>

    /**
     * v0.9.151：纠错变体生成与加权编辑代价模型迁入 Rust 后的一体化探测入口。
     * 传入离线 Seq2Seq 模型提示串（可为空），由 Rust 生成一处编辑变体、按代价排序并试算。
     */
    external fun probeAutoCorrection(modelHint: String): Array<String>

    /** v0.9.154：当前预编辑码下候选词的正音/正字提示（返回单元素数组，无提示为空串）。 */
    external fun cuoyinHint(preedit: String, word: String): Array<String>

    /**
     * v0.9.151：整句异步重排空闲轮询：0=继续 20ms 轮询，1=已更新候选，-1=空闲/超时停止。
     */
    external fun pollRescoring(): Int

    /** 清空组合状态 */
    external fun reset()

    /** v0.9.148：同步「不再推荐」隐藏词集合，过滤策略由 Rust 候选策略层执行 */
    external fun setHiddenWords(words: Array<String>)

    /** v0.9.148：同步本机上下文预测候选，候选重排与来源配额已由 Rust 执行 */
    external fun setContextPredictions(words: Array<String>)

    /** v0.9.149：同步异步纠错探测结果（preedit → 纠错词），纠错合并由 Rust 快照收尾执行 */
    external fun setCorrectionWords(preedit: String, words: Array<String>)

    /** v0.9.149：全量同步已上屏记忆（每项 key\u0001text），记忆提升由 Rust 快照收尾执行 */
    external fun setTypedHistory(entries: Array<String>)

    /** v0.9.149：增量记录一次上屏，供 Rust 记忆提升使用 */
    external fun rememberTypedHistory(preedit: String, text: String)

    /** v0.9.149：私有输入 / 关闭学习时禁用 Rust 侧已上屏记忆提升 */
    external fun setTypedHistoryAllowed(allowed: Boolean)

    /** 补充接口（阶段 11）：临时开关联想，英文模式下关掉，切回中文再打开 */
    external fun setPredictionAllowed(allowed: Boolean)

    /** 整句联想上下文：把最近上屏的文字交给引擎做神经重排（模型缺失时引擎自动降级） */
    external fun setRescoringContext(context: String)

    /**
     * 开关本地神经整句重排（4M int8 模型，完全离线）。需要重建引擎会话；
     * 引擎尚未 init 时只记录偏好。
     */
    external fun setNeuralRerankEnabled(enabled: Boolean): Boolean

    /** 学习库超过 20 万条或 20MB 时清理旧记录并重建会话；返回删除行数，0 未超限，-1 重建失败 */
    external fun pruneLearning(): Long

    /** 重置学习数据（个人词频、联想 ngram 等）并重建会话；成功返回 true */
    external fun resetLearning(): Boolean

    /**
     * 通知引擎：无组字状态下退格删掉了输入框里刚上屏的一个字符。
     * 用于「退格删光重打同一拼音换词」时撤销上次学习；必须在 enginePost 队列中按序调用。
     */
    external fun noteBackspace()

    /**
     * 临时开关学习写入（密码等敏感输入框静音，普通输入框恢复）。
     * 只吞写入、保留学习读取与候选排序，不重建会话也不清当前组字；返回最终是否成功处于目标状态。
     */
    external fun setLearningEnabled(enabled: Boolean): Boolean

    /**
     * 全拼模糊音开关（zh/z、ch/c、sh/s、n/l、f/h、r/l、前后鼻音等）。
     * 引擎会重建会话并保留个人短语；返回最终是否成功处于目标状态。
     */
    external fun setFuzzyEnabled(enabled: Boolean): Boolean

    /**
     * 自动纠正拼音笔误开关；关闭后引擎不再给出纠错候选，Rust 纠错探测也直接短路。
     * 引擎会重建会话并保留个人短语；返回最终是否成功处于目标状态。
     */
    external fun setAutocorrectEnabled(enabled: Boolean): Boolean

    /**
     * 内存压力回调：释放纯查询缓存（词库页/整句/联想/模糊/句模型续算），
     * 不改变当前组字、学习数据与后续候选结果；需在引擎线程调用。
     */
    external fun trimMemory()

    /**
     * 补充接口：释放引擎资源（写完学习日志、停掉后台写线程）。
     * 在 ImeService.onDestroy 时调用；无参数无返回值，不改变“只传字符串和字符串数组”的边界约定。
     */
    external fun shutdown()
}