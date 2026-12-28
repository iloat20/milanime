package com.milanime

/**
 * v0.9.231：学习水杉输入法 0.11.0 的「成对标点自动补全」纯策略。
 *
 * - 中文模式且开关开启时，标点键上屏一个已知前半个（如 `（`、`“`、`《`）后，
 *   宿主紧接着在光标右侧补对应后半个，光标停在两半之间；
 * - 补上的后半个记入最多 16 层的栈，按输入会话隔离；再按同一闭合符号且光标后确实仍是它时，
 *   在批量编辑里删掉后半个再原样写回，让光标跨过它；
 * - 读不出光标后文、符号不匹配、输入会话切换或用户真实移动光标时清栈，退回照常输入。
 *
 * 不依赖 Android，便于 JVM 单测；是否读写编辑器由 ImeService 决定。
 */
object PairedPunctuationPolicy {
    const val STACK_LIMIT = 16

    data class Completion(val opening: String, val closing: String)

    /** 仅中文引号/括号成对；ASCII 引号与 ASCII `<` 不作为自动补全目标，避免代码/比较符误补。 */
    private val PAIRS: Map<String, String> = mapOf(
        "“" to "”",
        "‘" to "’",
        "（" to "）",
        "《" to "》",
        "〈" to "〉",
        "【" to "】",
        "「" to "」",
        "『" to "』",
        "〖" to "〗",
    )

    private val CLOSINGS: Set<String> = PAIRS.values.toSet()

    fun closingFor(opening: String): String? = PAIRS[opening]

    fun isClosingSymbol(symbol: String): Boolean = symbol in CLOSINGS

    /** 本次上屏是否有可自动补全的后半个；只接受单个字符的前半个，且必须开关开启。 */
    fun completion(committed: String, enabled: Boolean): Completion? {
        if (!enabled || committed.length != 1) return null
        val closing = PAIRS[committed] ?: return null
        return Completion(committed, closing)
    }

    /** 已补在光标右侧、等待用户跨过的后半个栈，最内层在最后；最多保留 STACK_LIMIT 层。 */
    class Stack(private val limit: Int = STACK_LIMIT) {
        private data class Entry(val closing: String, val session: Long)

        private val entries = ArrayDeque<Entry>()

        fun isEmpty(): Boolean = entries.isEmpty()

        fun size(): Int = entries.size

        fun clear() = entries.clear()

        /** session <= 0 表示不知道是哪个输入框，不记录。 */
        fun push(closing: String, session: Long) {
            if (session <= 0L || closing.isEmpty()) return
            entries.addLast(Entry(closing, session))
            while (entries.size > limit) entries.removeFirst()
        }

        /**
         * 尝试跨过最内层后半个。只有最内层与本次闭合符号一致、输入会话一致，
         * 且编辑器读到的光标后文确实以该后半个开头时才成功并弹栈；
         * 否则清栈并返回 false（读不出后文也清栈，宁可不跨过）。
         */
        fun stepOver(closing: String, session: Long, following: CharSequence?): Boolean {
            if (entries.isEmpty()) return false
            val top = entries.last()
            if (top.closing != closing || top.session != session || session <= 0L) {
                clear()
                return false
            }
            if (following == null || !following.toString().startsWith(closing)) {
                clear()
                return false
            }
            entries.removeLast()
            return true
        }
    }
}