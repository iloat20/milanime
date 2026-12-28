package com.milanime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class ArithmeticResultPolicyTest {
    private fun value(s: String): String? = ArithmeticResultPolicy.evaluate(s)?.value

    @Test fun basicFourOperationsAndPrecedence() {
        assertEquals("144", value("12*12"))
        assertEquals("14", value("2+3*4"))
        assertEquals("10", value("(1+4)*2"))
        assertEquals("7", value("10-3"))
        assertEquals("2", value("8/4"))
        assertEquals("0.3", value("0.1+0.2"))
        assertEquals("3.3333333333", value("10/3"))
        assertEquals("10000000", value("50/3*600000"))
    }

    @Test fun fullWidthAndUnicodeOperators() {
        assertEquals("144", value("１２×１２"))
        assertEquals("6", value("（１＋２）×２"))
        assertEquals("3.5", value("1．5＋2"))
        assertEquals("9", value("12÷4+6"))
    }

    @Test fun afterEqualsOnlyCommitsResult() {
        val r = ArithmeticResultPolicy.evaluate("12*12=")
        assertNotNull(r)
        assertEquals("144", r!!.value)
        assertEquals("144", r.commitText())
        assertEquals("= 144", r.label())
        assertEquals("=144", ArithmeticResultPolicy.evaluate("12*12")!!.commitText())
        assertEquals("= 144", ArithmeticResultPolicy.evaluate("12*12")!!.label())
        assertEquals("144", ArithmeticResultPolicy.evaluate("12*12 = ")!!.commitText())
    }

    @Test fun incompleteOrInvalidExpressionsReturnNull() {
        assertNull(ArithmeticResultPolicy.evaluate(null))
        assertNull(ArithmeticResultPolicy.evaluate(""))
        assertNull(ArithmeticResultPolicy.evaluate("123"))
        assertNull(ArithmeticResultPolicy.evaluate("12*"))
        assertNull(ArithmeticResultPolicy.evaluate("12*("))
        assertNull(ArithmeticResultPolicy.evaluate("12/0"))
        assertNull(ArithmeticResultPolicy.evaluate("1/0+2"))
        assertNull(ArithmeticResultPolicy.evaluate("."))
        assertNull(ArithmeticResultPolicy.evaluate("1..2+3"))
        assertNull(ArithmeticResultPolicy.evaluate("2^3"))
    }

    @Test fun datesAndPhoneNumbersAreNotExpressions() {
        assertNull(ArithmeticResultPolicy.evaluate("2026-10-08"))
        assertNull(ArithmeticResultPolicy.evaluate("2026/10/08"))
        assertNull(ArithmeticResultPolicy.evaluate("138-1234-5678"))
        assertNull(ArithmeticResultPolicy.evaluate("0571-88886666"))
        assertNull(ArithmeticResultPolicy.evaluate("10-08"))
        assertNull(ArithmeticResultPolicy.evaluate("100/5/2"))
        // 带空格或混用运算符仍算算式
        assertEquals("5", value("20 - 10 - 5"))
        assertEquals("40", value("100/5*2"))
        assertEquals("5", value("10 - 5"))
    }

    @Test fun trailingOtherTextFindsOnlyTrailingExpression() {
        assertEquals("144", value("答案12*12"))
        assertEquals("42", value("abc 40+2"))
        assertEquals("5", value("2026-10-08 2+3"))
    }

    @Test fun hugeResultRejectedAndLongInputBounded() {
        assertNull(ArithmeticResultPolicy.evaluate("99999999*99999999"))
        // 只看最后 64 个字符：前缀很远、末尾不是算式时不给结果
        assertNull(ArithmeticResultPolicy.evaluate("1+1" + " ".repeat(80)))
    }
}
