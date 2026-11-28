package tmt.kotlin.model

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test

class FindingIdAndSanitizeTest {
    @Test
    fun `finding id is move-resilient and sensitive to expression changes`() {
        val id1 = FindingId.compute(
            relativeFile = "src/main/kotlin/Checkout.kt",
            enclosingScope = "Checkout.freeShipping",
            rule = "comparison-boundary",
            expression = "price >= 5000",
            mutation = "price > 5000",
            occurrenceInScope = 0,
            relativeColumn = 12,
        )
        val id2 = FindingId.compute(
            relativeFile = "src\\main\\kotlin\\Checkout.kt",
            enclosingScope = "Checkout.freeShipping",
            rule = "comparison-boundary",
            expression = "price   >=  5000",
            mutation = "price > 5000",
            occurrenceInScope = 0,
            relativeColumn = 12,
        )
        val id3 = FindingId.compute(
            relativeFile = "src/main/kotlin/Checkout.kt",
            enclosingScope = "Checkout.freeShipping",
            rule = "comparison-boundary",
            expression = "price >= 5000",
            mutation = "price < 5000",
            occurrenceInScope = 0,
            relativeColumn = 12,
        )
        assertEquals(32, id1.length)
        assertEquals(id1, id2)
        assertNotEquals(id1, id3)
    }

    @Test
    fun `inline suppression detects same line and standalone comment above`() {
        val lines = listOf(
            "fun demo(x: Int): Boolean {",
            "    // tmt:ignore intentional boundary",
            "    val a = x >= 10",
            "    val b = x >= 20 // tmt:ignore",
            "    /* tmt:ignore block reason */",
            "    val c = x >= 30",
            "    val d = x >= 40",
            "}",
        )
        assertEquals("intentional boundary", FindingId.findInlineSuppression(lines, 3))
        assertEquals("inline directive", FindingId.findInlineSuppression(lines, 4))
        assertEquals("block reason", FindingId.findInlineSuppression(lines, 6))
        assertNull(FindingId.findInlineSuppression(lines, 7))
    }

    @Test
    fun `terminal sanitizer strips ansi, osc, bidi, and newlines`() {
        val malicious = "\u001B[31mred\u001B[0m \u001B]0;title\u0007\u202Eevil\nline2\r\t\u0000ok"
        val cleaned = Sanitize.terminal(malicious)
        assertEquals(-1, cleaned.indexOf('\u001B'))
        assertEquals(-1, cleaned.indexOf('\u202E'))
        assertEquals(-1, cleaned.indexOf('\n'))
        assertEquals(-1, cleaned.indexOf('\r'))
        assertEquals(-1, cleaned.indexOf('\u0000'))
        assertEquals("red evil line2  ok", cleaned)
    }

    @Test
    fun `report counts enforce accounting identities`() {
        val valid = ReportCounts(
            sites = 3,
            mutantsRun = 5,
            killed = 3,
            survived = 2,
            survivorBreakdown = SurvivorBreakdown(reported = 1, suppressed = 1),
            unreached = 0,
            nonViable = 0,
            incomplete = 0,
            timedOut = 1,
        )
        valid.verifyIdentities()
        assertEquals(2, CampaignReport.computeExitCode(valid))

        val broken = valid.copy(mutantsRun = 99)
        assertThrows(IllegalArgumentException::class.java) { broken.verifyIdentities() }
    }
}
