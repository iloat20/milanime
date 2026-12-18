package com.example.miniime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Test

class KeyHitAreaTest {
    private data class R(val id: Char, val l: Float, val t: Float, val r: Float, val b: Float)
    private val keys = listOf(
        R('a', 0f, 0f, 100f, 100f),
        R('b', 110f, 0f, 210f, 100f),
        R('c', 0f, 110f, 100f, 210f),
    )
    private fun hit(x: Float, y: Float) = locateKey(keys, x, y, { it.l }, { it.t }, { it.r }, { it.b })

    @Test fun exactHitReturnsKeyWithoutShift() {
        val h = hit(50f, 50f)!!
        assertEquals('a', h.item.id)
        assertEquals(0f, h.shiftX, 0f)
        assertEquals(0f, h.shiftY, 0f)
    }

    @Test fun gapBetweenKeysGoesToNearestKeyAndShiftsIntoIt() {
        val h = hit(105f, 50f)!!
        assertEquals('a', h.item.id)
        assertEquals(-5f, h.shiftX, 0.001f)
        assertEquals(0f, h.shiftY, 0.001f)
        assertEquals(100f, 105f + h.shiftX, 0.001f)
    }

    @Test fun gapBetweenRowsGoesToNearestKey() {
        val h = hit(50f, 105f)!!
        assertEquals('a', h.item.id)
        assertEquals(0f, h.shiftX, 0.001f)
        assertEquals(-5f, h.shiftY, 0.001f)
    }

    @Test fun emptyKeyboardReturnsNull() {
        val h = locateKey(emptyList<R>(), 0f, 0f, { it.l }, { it.t }, { it.r }, { it.b })
        assertEquals(null, h)
    }
}
