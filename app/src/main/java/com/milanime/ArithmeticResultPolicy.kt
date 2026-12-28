package com.milanime

import java.math.BigDecimal
import java.math.MathContext
import java.math.RoundingMode

/**
 * 光标前末尾的简单四则算式结果（v0.9.232，离线纯 Kotlin 重写）：
 *
 * 只认加减乘除、括号、小数点和一元正负号；`×` `÷` 与全角数字/运算符一并识别。
 * 算式须以数字或右括号结尾、至少含一次二元运算；`2026-10-08`、`138-1234-5678` 等
 * 号码/日期写法不触发。末尾已有 `=` 时只上屏结果，否则上屏 `=结果`。
 * 使用 BigDecimal 计算；除不尽保留 10 位小数；除零或绝对值达到 10^15 不显示。
 */
object ArithmeticResultPolicy {
    const val MAX_CONTEXT = 64
    internal const val MAX_FRACTION_DIGITS = 10
    private val LIMIT: BigDecimal = BigDecimal.TEN.pow(15)
    private val INTERMEDIATE_LIMIT: BigDecimal = BigDecimal.TEN.pow(30)
    private val DIVISION = MathContext.DECIMAL128

    data class Result(val value: String, val afterEquals: Boolean) {
        /** 点按后上屏文字：算式后已有 `=` 时只上屏结果，否则 `=结果`。 */
        fun commitText(): String = if (afterEquals) value else "=$value"

        /** 候选栏显示文字。 */
        fun label(): String = "= $value"
    }

    /** 读取光标前末尾算式；不是完整算式/除零/过大时为 null。 */
    fun evaluate(before: CharSequence?): Result? {
        if (before == null || before.isEmpty()) return null
        val from = (before.length - MAX_CONTEXT).coerceAtLeast(0)
        val text = StringBuilder(before.length - from)
        for (i in from until before.length) text.append(normalize(before[i]))
        var end = text.length
        while (end > 0 && text[end - 1] == ' ') end--
        if (end == 0) return null
        val afterEquals = text[end - 1] == '='
        if (afterEquals) {
            end--
            while (end > 0 && text[end - 1] == ' ') end--
        }
        if (end == 0) return null
        var start = end
        while (start > 0 && expressionChar(text[start - 1])) start--
        // 从最长后缀开始试：前面混入的多余运算符/右括号剥掉后，剩余部分仍可能是完整算式。
        for (candidate in start until end) {
            val first = text[candidate]
            if (!isDigit(first) && first != '(' && first != '-' && first != '.') continue
            // 不从一个数中间开始：`123+4` 里的 `23+4` 不是用户写的算式。
            if (candidate > 0 && (isDigit(text[candidate - 1]) || text[candidate - 1] == '.')) continue
            val expression = text.substring(candidate, end)
            val parser = Parser(expression)
            val value = parser.parse()
            // 除零/中间值超限后不能丢掉出错部分继续尝试后缀，否则 `1/0+2` 会被当成 `0+2`。
            if (parser.failed) return null
            if (value == null) continue
            if (looksLikeNumberSequence(expression)) return null
            val formatted = format(value) ?: return null
            return Result(formatted, afterEquals)
        }
        return null
    }

    internal fun normalize(c: Char): Char = when (c) {
        in '０'..'９' -> '0' + (c - '０')
        '＋' -> '+'
        '－', '−' -> '-'
        '＊', '×' -> '*'
        '／', '÷' -> '/'
        '（' -> '('
        '）' -> ')'
        '．' -> '.'
        '＝' -> '='
        '　' -> ' '
        else -> c
    }

    private fun isDigit(c: Char): Boolean = c in '0'..'9'

    private fun expressionChar(c: Char): Boolean =
        isDigit(c) || c == '.' || c == '+' || c == '-' || c == '*' || c == '/' || c == '(' || c == ')' || c == ' '

    /**
     * 形式是算式但实际为日期/号码的写法：同一种 `-` 或 `/` 连着的纯数字段 ≥2，
     * 或出现以 0 开头的多位整数。代价是不带空格的 `20-10-5` 不算，写成带空格即可。
     */
    internal fun looksLikeNumberSequence(expression: String): Boolean {
        for (i in 0 until expression.length - 1) {
            val numberStart = i == 0 || (!isDigit(expression[i - 1]) && expression[i - 1] != '.')
            if (numberStart && expression[i] == '0' && isDigit(expression[i + 1])) return true
        }
        var separator = '\u0000'
        var separators = 0
        var digitBefore = false
        for (c in expression) {
            if (isDigit(c)) {
                digitBefore = true
                continue
            }
            if ((c != '-' && c != '/') || !digitBefore || (separator != '\u0000' && c != separator)) return false
            separator = c
            separators++
            digitBefore = false
        }
        return digitBefore && separators >= 2
    }

    private fun format(value: BigDecimal): String? {
        if (value.abs().compareTo(LIMIT) >= 0) return null
        val rounded = if (value.scale() > MAX_FRACTION_DIGITS) {
            value.setScale(MAX_FRACTION_DIGITS, RoundingMode.HALF_UP)
        } else value
        if (rounded.signum() == 0) return "0"
        return rounded.stripTrailingZeros().toPlainString()
    }

    /** 递归下降：expr := term (('+'|'-') term)*，term := factor (('*'|'/') factor)*，factor := ('-'|'+') factor | number | '(' expr ')'。 */
    private class Parser(private val text: String) {
        private var position = 0
        private var operations = 0
        var failed = false
            private set

        fun parse(): BigDecimal? {
            val value = expression()
            skipSpaces()
            if (failed || value == null || position != text.length || operations == 0) return null
            return value
        }

        private fun expression(): BigDecimal? {
            var value = term() ?: return null
            while (!failed) {
                skipSpaces()
                if (!peek('+') && !peek('-')) return value
                val operator = text[position++]
                val right = term() ?: return null
                value = if (operator == '+') value.add(right) else value.subtract(right)
                if (value.abs().compareTo(INTERMEDIATE_LIMIT) > 0) {
                    failed = true
                    return null
                }
                operations++
            }
            return value
        }

        private fun term(): BigDecimal? {
            var value = factor() ?: return null
            while (!failed) {
                skipSpaces()
                if (!peek('*') && !peek('/')) return value
                val operator = text[position++]
                val right = factor() ?: return null
                value = if (operator == '*') {
                    value.multiply(right)
                } else {
                    if (right.signum() == 0) {
                        failed = true
                        return null
                    }
                    value.divide(right, DIVISION)
                }
                if (value.abs().compareTo(INTERMEDIATE_LIMIT) > 0) {
                    failed = true
                    return null
                }
                operations++
            }
            return value
        }

        private fun factor(): BigDecimal? {
            skipSpaces()
            if (position >= text.length) return null
            val c = text[position]
            if (c == '-' || c == '+') {
                position++
                val value = factor() ?: return null
                return if (c == '+') value else value.negate()
            }
            if (c == '(') {
                position++
                val value = expression() ?: return null
                skipSpaces()
                if (!peek(')')) return null
                position++
                return value
            }
            return number()
        }

        private fun number(): BigDecimal? {
            val start = position
            var dots = 0
            while (position < text.length) {
                val c = text[position]
                if (c == '.') dots++
                else if (!isDigit(c)) break
                position++
            }
            val literal = text.substring(start, position)
            if (literal.isEmpty() || dots > 1 || literal == ".") return null
            val normalized = when {
                literal.startsWith(".") -> "0$literal"
                literal.endsWith(".") -> "${literal}0"
                else -> literal
            }
            return try { BigDecimal(normalized) } catch (_: NumberFormatException) { null }
        }

        private fun peek(expected: Char): Boolean =
            position < text.length && text[position] == expected

        private fun skipSpaces() {
            while (position < text.length && text[position] == ' ') position++
        }
    }
}