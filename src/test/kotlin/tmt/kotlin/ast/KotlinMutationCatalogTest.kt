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
        assertTrue("null-fallback" in rules, "Expected null-fallback in $rules")
        assertTrue("safe-call-force" in rules, "Expected safe-call-force in $rules")
        assertTrue("coroutines-dispatcher" in rules, "Expected coroutines-dispatcher in $rules")
        assertTrue("android-view-visibility" in rules, "Expected android-view-visibility in $rules")
        assertTrue("android-bundle-default" in rules, "Expected android-bundle-default in $rules")
        assertTrue("compose-remember-key" in rules, "Expected compose-remember-key in $rules")
        assertTrue("coroutines-cancellation-check" in rules, "Expected coroutines-cancellation-check in $rules")
        assertTrue("sequence-end" in rules, "Expected sequence-end in $rules")
        assertTrue("return-value" in rules, "Expected return-value in $rules")
    }

    @Test
    fun `bitmask attainability jumps holes during threshold discovery`() {
        val src = "fun hasFlag(flags: Int): Boolean = (flags and 0xF0) >= 0x20"
        val (candidates, _) = MutationCatalog.discover("Flags.kt", src, MutationProfile.TARGETED)
        val thresholds = candidates.filter { it.rule == "integer-threshold" }.map { it.mutation }
        assertTrue(thresholds.any { it.endsWith(">= 16") }, "Expected 16 (0x10), got $thresholds")
    }

    /** A variable declared with a final type looks the same to later calls whatever is assigned; any other type may be narrowed. */
    @Test
    fun `a fallback stored in a variable is probed only when the declared type is final`() {
        fun isProbed(body: String): Boolean = MutationCatalog.discover("App.kt", "fun f() { $body }\nfun lookup(): Int? = null", MutationProfile.TARGETED).first
            .single { it.rule == "null-fallback" }.probeSpec != null
        assertTrue(isProbed("val n: Int = lookup() ?: 0; pick(n)"))
        assertTrue(isProbed("var n: Int = 1; n = lookup() ?: 0; pick(n)"))
        for (body in listOf("val n = lookup() ?: 0; pick(n)", "val n: Any = lookup() ?: 0; pick(n)", "val n: Int? = lookup() ?: 0; pick(n)", "var n: Any = 1; n = lookup() ?: 0; pick(n)")) {
            assertEquals(false, isProbed(body), body)
        }
    }

    /** Another file or a library may declare `fun User?.isAdult()`, which a nullable receiver selects even next to a member of that name. */
    @Test
    fun `a null check stays mutable whatever the checked call is`() {
        fun mutations(call: String, declarations: String = ""): Set<String> {
            val src = """
                package demo
                import demo.text.*
                $declarations
                fun check(s: String?, u: User?, xs: List<Int>?): Boolean = $call
                fun guard(s: String?, u: User?, xs: List<Int>?): Boolean { if (${call.substringBefore(" != ")} == null) return false; return ${call.substringAfter("&& ")} }
            """.trimIndent()
            val scopes = setOf("check", "guard")
            return MutationCatalog.discover("App.kt", src, MutationProfile.TARGETED).first
                .filter { it.enclosingScope in scopes && it.rule in setOf("logical-operator", "logical-operand", "guard-outcome") }
                .map { it.mutantTag!! }.toSet()
        }
        val all = setOf("logic:||", "logic:lhs", "logic:rhs", "guard:skip")
        val user = "class User(val age: Int) { fun isAdult(limit: Int) = age > limit }"
        for (call in listOf(
            "s != null && s.isValid()", "s != null && s.size", "s != null && s.isNotEmpty()", "xs != null && xs.isSorted()",
            "u != null && u.isAdult()", "u != null && u.isAdult(17)", "u != null && u.age > 2", "s != null && s.length > 2", "xs != null && xs.isEmpty()",
        )) {
            assertEquals(all, mutations(call, user), call)
        }
    }

    @Test
    fun `only a returned empty Optional and a plain rethrow are left alone`() {
        fun rules(line: String) = MutationCatalog.discover("App.kt", "import java.util.Optional\nimport java.util.Optional.empty\n$line", MutationProfile.TARGETED).first.map { it.rule }.toSet()
        for (empty in listOf("Optional.empty()", "(Optional.empty<String>())", "java.util.Optional.empty()", "empty()")) {
            assertEquals(emptySet<String>(), rules("fun f(): Optional<String> = $empty"), empty)
        }
        // `null` is another value than the empty Optional, and the other way round.
        assertEquals(setOf("optional-empty"), rules("fun f(): Optional<String>? = Optional.empty()"))
        assertEquals(emptySet<String>(), rules("fun f(): Optional<String>? = null"))
        for (value in listOf("if (ok) Optional.of(\"a\") else Optional.empty()", "Optional.empty<String>().or { g() }", "g(\"Optional.empty\")", "Other.empty()")) {
            assertEquals(setOf("optional-empty"), rules("fun f(ok: Boolean): Optional<String> = $value"), value)
        }
        assertEquals(emptySet<String>(), rules("fun f() { try { g() } catch (e: Exception) { log(e); throw (e) } }"))
        for (thrown in listOf("IllegalStateException(e)", "e.cause!!", "other")) {
            assertEquals(setOf("catch-path"), rules("fun f() { try { g() } catch (e: Exception) { throw $thrown } }"), thrown)
        }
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
