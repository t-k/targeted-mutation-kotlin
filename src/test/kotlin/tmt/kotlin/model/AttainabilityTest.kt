package tmt.kotlin.model

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class AttainabilityTest {
    @Test
    fun `non-negative constraint filters negative values`() {
        val c = DomainConstraint.NonNegative
        assertFalse(c.isPossible(-1L))
        assertTrue(c.isPossible(0L))
        assertNull(c.prevPossible(-1L))
        assertEquals(0L, c.nextPossible(-5L))
        assertNull(c.nextPossible(-5L, upperBound = -1L))
    }

    @Test
    fun `bitmask jumps holes accurately`() {
        val c = DomainConstraint.BitMask(0xF0L)
        assertTrue(c.isPossible(0x00L))
        assertTrue(c.isPossible(0x10L))
        assertFalse(c.isPossible(0x1FL))
        assertEquals(0x10L, c.prevPossible(0x1FL))
        assertEquals(0x20L, c.nextPossible(0x11L))
        assertNull(c.nextPossible(0xF1L))
    }

    @Test
    fun `left shift constraint finds nearest multiples`() {
        val c = DomainConstraint.LeftShift(3) // multiples of 8
        assertTrue(c.isPossible(16L))
        assertFalse(c.isPossible(17L))
        assertEquals(16L, c.prevPossible(23L))
        assertEquals(24L, c.nextPossible(17L))
        assertEquals(-8L, c.prevPossible(-1L))
        assertEquals(0L, c.nextPossible(-7L))
    }

    @Test
    fun `modulo constraint bounds range`() {
        val c = DomainConstraint.Modulo(10L)
        assertTrue(c.isPossible(9L))
        assertFalse(c.isPossible(10L))
        assertTrue(c.isPossible(-9L))
        assertFalse(c.isPossible(-10L))
        assertEquals(9L, c.prevPossible(100L))
        assertEquals(-9L, c.nextPossible(-100L))
        assertNull(c.nextPossible(10L))
        assertNull(c.prevPossible(-10L))
    }

    @Test
    fun `intersect constraint combines non-negative and bitmask`() {
        val c = DomainConstraint.fromTag("non-negative;mask:6")
        assertTrue(c.isPossible(0L))
        assertTrue(c.isPossible(2L))
        assertTrue(c.isPossible(4L))
        assertTrue(c.isPossible(6L))
        assertFalse(c.isPossible(3L))
        assertEquals(4L, c.prevPossible(5L))
        assertEquals(6L, c.nextPossible(5L))
        assertNull(c.prevPossible(-1L))
    }
}
