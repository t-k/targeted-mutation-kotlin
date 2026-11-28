package tmt.kotlin.ast

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import tmt.kotlin.model.MutationProfile

class KotlinMutationCatalogTest {
    @Test
    fun `targeted profile discovers comparison boundary, negation, threshold, and margin`() {
        val src = """
            package demo

            fun freeShipping(price: Int): Boolean = price >= 5000
            fun canAfford(balance: Int, price: Int): Boolean = balance >= price
        """.trimIndent()

        val (candidates, nextSite) = MutationCatalog.discover(
            relativeFile = "src/main/kotlin/demo/Checkout.kt",
            sourceText = src,
            profile = MutationProfile.TARGETED,
        )

        assertEquals(3, nextSite)
        val rules = candidates.map { it.rule }.toSet()
        assertTrue("comparison-boundary" in rules)
        assertTrue("comparison-negation" in rules)
        assertTrue("integer-threshold" in rules)
        assertTrue("comparison-margin" in rules)
        assertTrue(candidates.any { it.mutation == "price >= 4999" })
        assertTrue(candidates.any { it.mutation == "price >= 5001" })
        assertTrue(candidates.any { it.mutation == "balance >= (price - 1)" })
        assertTrue(candidates.any { it.mutation == "balance >= (price + 1)" })
        assertTrue(candidates.all { it.probeSpec != null })
    }

    @Test
    fun `conventional profile omits threshold and margin synthesis`() {
        val src = "fun check(price: Int, min: Int): Boolean = price >= 5000 && price >= min"
        val (candidates, _) = MutationCatalog.discover("Check.kt", src, MutationProfile.CONVENTIONAL)
        assertFalse(candidates.any { it.rule == "integer-threshold" })
        assertFalse(candidates.any { it.rule == "comparison-margin" })
        assertTrue(candidates.any { it.rule == "comparison-boundary" })
        assertTrue(candidates.any { it.rule == "comparison-negation" })
    }

    @Test
    fun `full profile discovers kotlin null-safety, ranges, rounding order, and android-coroutines rules`() {
        val src = """
            package app

            import kotlinx.coroutines.Dispatchers

            fun discount(cents: Int, pct: Int): Int = (cents * pct) / 100

            fun rangeLoop(n: Int): Int {
                var sum = 0
                for (i in 0 until n) {
                    sum += i
                }
                return sum
            }

            fun fallback(name: String?): String = name ?: "guest"
            fun lengthOf(s: String?): Int? = s?.length

            fun androidAndCoroutines(bundle: Any, items: List<String>, active: Boolean) {
                val d = Dispatchers.IO
                val v = View.VISIBLE
                val flag = getBoolean("k", false)
                val x = remember(items) { items.first() }
                ensureActive()
                if (isActive && active) {
                    println(d)
                }
            }
        """.trimIndent()

        val (candidates, _) = MutationCatalog.discover("App.kt", src, MutationProfile.FULL)
        val rules = candidates.map { it.rule }.toSet()

        assertTrue("integer-rounding-order" in rules, "Expected integer-rounding-order in $rules")
        assertTrue("range-boundary" in rules, "Expected range-boundary in $rules")
        assertTrue("elvis-operator" in rules, "Expected elvis-operator in $rules")
        assertTrue("safe-call-force" in rules, "Expected safe-call-force in $rules")
        assertTrue("coroutines-dispatcher" in rules, "Expected coroutines-dispatcher in $rules")
        assertTrue("android-view-visibility" in rules, "Expected android-view-visibility in $rules")
        assertTrue("android-bundle-default" in rules, "Expected android-bundle-default in $rules")
        assertTrue("compose-remember-key" in rules, "Expected compose-remember-key in $rules")
        assertTrue("coroutines-cancellation-check" in rules, "Expected coroutines-cancellation-check in $rules")
        assertTrue("method-alternative" in rules, "Expected method-alternative in $rules")
        assertTrue("return-value" in rules, "Expected return-value in $rules")
    }

    @Test
    fun `bitmask attainability jumps holes during threshold discovery`() {
        val src = "fun hasFlag(flags: Int): Boolean = (flags and 0xF0) >= 0x20"
        val (candidates, _) = MutationCatalog.discover("Flags.kt", src, MutationProfile.TARGETED)
        val thresholds = candidates.filter { it.rule == "integer-threshold" }.map { it.mutation }
        assertTrue(thresholds.any { it.endsWith(">= 16") }, "Expected 16 (0x10), got $thresholds")
    }

    @Test
    fun `line range filtering and inline suppressions work`() {
        val src = """
            fun a(x: Int): Boolean = x >= 10
            // tmt:ignore known invariant
            fun b(x: Int): Boolean = x >= 20
        """.trimIndent()

        val (candidates, _) = MutationCatalog.discover(
            relativeFile = "Sample.kt",
            sourceText = src,
            profile = MutationProfile.TARGETED,
            lineRanges = listOf(LineRange(3, 3)),
        )
        assertTrue(candidates.isNotEmpty())
        assertTrue(candidates.all { it.span.startLine == 3 })
        assertTrue(candidates.all { it.inlineSuppression == "known invariant" })
    }
}
