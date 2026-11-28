package tmt.kotlin.campaign

import org.jetbrains.kotlin.lexer.KtTokens
import org.jetbrains.kotlin.psi.KtClass
import org.jetbrains.kotlin.psi.KtNamedFunction
import org.jetbrains.kotlin.psi.KtObjectDeclaration
import org.jetbrains.kotlin.psi.KtReturnExpression
import org.jetbrains.kotlin.psi.KtTreeVisitorVoid
import tmt.kotlin.ast.KotlinPsiParser
import tmt.kotlin.model.MutationCandidate
import tmt.kotlin.model.WitnessSuggestion

/**
 * Synthesizes actionable JUnit assertion suggestions for comparison boundary,
 * integer threshold, and assertion-gap findings.
 *
 * Emits copy-pasteable `assertTrue`/`assertFalse` calls ONLY for top-level or `object`
 * Boolean-returning functions where the comparison is directly returned (never for
 * non-Boolean methods, class member/operator functions, or `require(...)` preconditions).
 */
object WitnessSynthesizer {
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
        // Must return Boolean explicitly, must not be operator/override/private
        val returnType = fn.typeReference?.text?.trim()
        if (returnType != "Boolean") return null
        if (fn.hasModifier(KtTokens.OPERATOR_KEYWORD) || fn.hasModifier(KtTokens.OVERRIDE_KEYWORD) || fn.hasModifier(KtTokens.PRIVATE_KEYWORD)) {
            return null
        }

        // Must be a top-level function or inside a named `object` (not an instance class method)
        var qualifier = ""
        var cur = fn.parent
        while (cur != null) {
            when (cur) {
                is KtClass -> return null
                is KtObjectDeclaration -> {
                    val objName = cur.name ?: return null
                    qualifier = if (qualifier.isEmpty()) "$objName." else "$objName.$qualifier"
                }
            }
            cur = cur.parent
        }

        // Verify the comparison IS the directly returned expression (not inside require/check/if)
        val isDirectReturn = if (!fn.hasBlockBody()) {
            val body = fn.bodyExpression
            body != null && body.textRange.startOffset == candidate.span.startOffset && body.textRange.endOffset == candidate.span.endOffset
        } else {
            var direct = false
            fn.bodyBlockExpression?.accept(object : KtTreeVisitorVoid() {
                override fun visitReturnExpression(expression: KtReturnExpression) {
                    val ret = expression.returnedExpression
                    if (ret != null && ret.textRange.startOffset == candidate.span.startOffset && ret.textRange.endOffset == candidate.span.endOffset) {
                        direct = true
                    }
                }
            })
            direct
        }
        if (!isDirectReturn) return null

        val params = fn.valueParameters
        if (params.size != 1) return null
        val paramName = params[0].name ?: return null
        val paramType = params[0].typeReference?.text?.trim() ?: return null
        if (paramType != "Int" && paramType != "Long") return null
        if (spec.lhsExpr.trim() != paramName) return null

        val rhs = spec.rhsLongLiteral ?: return null
        val expectedOrig = spec.op.evalLong(targetValue, rhs)
        val argLiteral = if (paramType == "Long") "${targetValue}L" else targetValue.toString()
        val callExpr = "$qualifier$fnName($argLiteral)"
        val assertCall = if (expectedOrig) {
            "assertTrue($callExpr)"
        } else {
            "assertFalse($callExpr)"
        }
        val desc = "add a check for $callExpr == $expectedOrig"
        return WitnessSuggestion(code = assertCall, description = desc, verified = false)
    }
}
