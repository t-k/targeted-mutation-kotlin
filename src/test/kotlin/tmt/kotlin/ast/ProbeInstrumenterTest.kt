package tmt.kotlin.ast

import org.jetbrains.kotlin.psi.KtTreeVisitorVoid
import org.jetbrains.kotlin.com.intellij.psi.PsiErrorElement
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import tmt.kotlin.model.MutationProfile

class ProbeInstrumenterTest {
    @Test
    fun `instrumented file and runtime helper parse cleanly with zero syntax errors`() {
        val src = """
            package demo

            class Pricing {
                fun freeShipping(price: Int): Boolean = price >= 5000
                fun warm(temp: Double): Boolean = temp >= 36.5
            }
        """.trimIndent()

        val (candidates, _) = MutationCatalog.discover("Pricing.kt", src, MutationProfile.TARGETED)
        val (instrumented, siteIds) = ProbeInstrumenter.instrumentFileQualified(src, candidates)

        assertEquals(setOf(1, 2), siteIds)
        assertTrue(instrumented.contains("tmt_runtime.__TmtKotlinRuntime__.cmpNum(1,"))
        assertTrue(instrumented.contains("tmt_runtime.__TmtKotlinRuntime__.cmpFloat(2,"))
        assertNoSyntaxErrors("Pricing.kt", instrumented)

        val runtime = ProbeInstrumenter.generateRuntimeSource()
        assertNoSyntaxErrors("__TmtKotlinRuntime__.kt", runtime)
    }

    @Test
    fun `applySourceEdit produces syntactically valid mutated code`() {
        val src = "fun discount(cents: Int, pct: Int): Int = (cents * pct) / 100\n"
        val (candidates, _) = MutationCatalog.discover("Discount.kt", src, MutationProfile.FULL)
        val rounding = candidates.first { it.rule == "integer-rounding-order" }
        val edited = ProbeInstrumenter.applySourceEdit(src, rounding.span, rounding.replacementText)
        assertTrue(edited.contains("((cents / 100) * pct)"))
        assertNoSyntaxErrors("Discount.kt", edited)
    }

    private fun assertNoSyntaxErrors(name: String, code: String) {
        val ktFile = KotlinPsiParser.parse(name, code)
        val errors = mutableListOf<String>()
        ktFile.accept(object : KtTreeVisitorVoid() {
            override fun visitErrorElement(element: PsiErrorElement) {
                errors.add(element.errorDescription)
            }
        })
        assertTrue(errors.isEmpty(), "Syntax errors in $name: $errors\n$code")
    }
}
