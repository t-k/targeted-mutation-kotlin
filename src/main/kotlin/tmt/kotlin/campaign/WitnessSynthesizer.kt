package tmt.kotlin.campaign

import org.jetbrains.kotlin.psi.KtNamedFunction
import org.jetbrains.kotlin.psi.KtTreeVisitorVoid
import tmt.kotlin.ast.KotlinPsiParser
import tmt.kotlin.model.ComparisonOp
import tmt.kotlin.model.MutationCandidate
import tmt.kotlin.model.WitnessSuggestion

/**
 * Synthesizes actionable JUnit assertion suggestions for comparison boundary,
 * integer threshold, and assertion-gap findings.
 */
object WitnessSynthesizer {
    /**
     * Attempts to synthesize a concrete JUnit assertion (e.g. `assertFalse(freeShipping(4999))`)
     * when the candidate lives inside a single-parameter top-level Boolean function returning the comparison.
     */
    fun suggestForComparison(
        sourceText: String,
        candidate: MutationCandidate,
        distinguishingLong: Long?,
    ): WitnessSuggestion? {
        val spec = candidate.probeSpec ?: return null
        val targetValue = distinguishingLong ?: spec.rhsLongLiteral ?: return null

        val ktFile = runCatching { KotlinPsiParser.parse(candidate.file.substringAfterLast('/'), sourceText) }
            .getOrNull() ?: return null

        var matchedFn: KtNamedFunction? = null
        ktFile.accept(object : KtTreeVisitorVoid() {
            override fun visitNamedFunction(function: KtNamedFunction) {
                super.visitNamedFunction(function)
                val range = function.textRange
                if (candidate.span.startOffset >= range.startOffset && candidate.span.endOffset <= range.endOffset) {
                    matchedFn = function
                }
            }
        })

        val fn = matchedFn ?: return null
        val fnName = fn.name ?: return null
        val params = fn.valueParameters
        if (params.size != 1) return null
        val paramName = params[0].name ?: return null
        val paramType = params[0].typeReference?.text?.trim() ?: return null
        if (paramType != "Int" && paramType != "Long") return null
        if (spec.lhsExpr.trim() != paramName) return null

        val rhs = spec.rhsLongLiteral ?: return null
        val expectedOrig = spec.op.evalLong(targetValue, rhs)
        val argLiteral = if (paramType == "Long") "${targetValue}L" else targetValue.toString()
        val assertCall = if (expectedOrig) {
            "assertTrue($fnName($argLiteral))"
        } else {
            "assertFalse($fnName($argLiteral))"
        }
        val desc = "add a check for $fnName($argLiteral) == $expectedOrig"
        return WitnessSuggestion(code = assertCall, description = desc, verified = false)
    }
}
