package tmt.kotlin.campaign

import org.jetbrains.kotlin.lexer.KtTokens
import org.jetbrains.kotlin.psi.KtCatchClause
import org.jetbrains.kotlin.psi.KtClass
import org.jetbrains.kotlin.psi.KtFile
import org.jetbrains.kotlin.psi.KtForExpression
import org.jetbrains.kotlin.psi.KtFunctionLiteral
import org.jetbrains.kotlin.psi.KtLambdaExpression
import org.jetbrains.kotlin.psi.KtNamedFunction
import org.jetbrains.kotlin.psi.KtObjectDeclaration
import org.jetbrains.kotlin.psi.KtProperty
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
        parsedFile: KtFile? = null,
    ): WitnessSuggestion? {
        val spec = candidate.probeSpec ?: return null

        val ktFile = parsedFile ?: runCatching { KotlinPsiParser.parse(candidate.file.substringAfterLast('/'), sourceText) }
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

        // Verify the comparison IS the directly returned expression (not inside require/check/if or nested lambdas)
        var otherLiteralReturns = mutableSetOf<Boolean>()
        val isDirectReturn = if (!fn.hasBlockBody()) {
            val body = fn.bodyExpression
            body != null && body.textRange.startOffset == candidate.span.startOffset && body.textRange.endOffset == candidate.span.endOffset
        } else {
            var direct = false
            fn.bodyBlockExpression?.accept(object : KtTreeVisitorVoid() {
                override fun visitNamedFunction(function: KtNamedFunction) {
                    // Do not descend into nested local functions
                }

                override fun visitLambdaExpression(lambdaExpression: KtLambdaExpression) {
                    // Do not descend into nested lambdas
                }

                override fun visitReturnExpression(expression: KtReturnExpression) {
                    if (expression.getTargetLabel() != null) return
                    val ret = expression.returnedExpression
                    if (ret != null && ret.textRange.startOffset == candidate.span.startOffset && ret.textRange.endOffset == candidate.span.endOffset) {
                        direct = true
                    } else {
                        when (ret?.text?.trim()) {
                            "true" -> otherLiteralReturns.add(true)
                            "false" -> otherLiteralReturns.add(false)
                        }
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

        val rhs = spec.rhsLongLiteral ?: resolveScopedConstantLong(ktFile, fn, spec.rhsExpr.trim()) ?: return null
        val effectiveTarget = distinguishingLong ?: rhs
        val expectedOrig = spec.op.evalLong(effectiveTarget, rhs)
        // Suppress example call if another return path in the block returns the same boolean literal
        // (early-return guard may intercept the synthesized input and mask the mutation).
        if (expectedOrig in otherLiteralReturns) return null

        val argLiteral = if (paramType == "Long") "${effectiveTarget}L" else effectiveTarget.toString()
        val callExpr = "$qualifier$fnName($argLiteral)"
        val assertCall = if (expectedOrig) {
            "assertTrue($callExpr)"
        } else {
            "assertFalse($callExpr)"
        }
        val desc = "add a check for $callExpr == $expectedOrig"
        return WitnessSuggestion(code = assertCall, description = desc, verified = false)
    }

    /**
     * Resolves an integer constant referenced by [ident] ONLY when its declaring scope
     * can be unambiguously matched (top-level `val`/`const val`, enclosing `object`, or
     * explicitly qualified `ObjectName.CONST` in the same file). Never steals a same-named
     * property from an unrelated object/class.
     */
    private fun resolveScopedConstantLong(
        ktFile: org.jetbrains.kotlin.psi.KtFile,
        enclosingFn: KtNamedFunction,
        ident: String,
    ): Long? {
        if (ident.isBlank()) return null

        fun parseLongInit(prop: KtProperty): Long? {
            if (prop.isVar) return null
            val initText = prop.initializer?.text?.trim()?.replace("_", "")
                ?.removeSuffix("L")?.removeSuffix("l") ?: return null
            return initText.toLongOrNull()
        }

        if ('.' in ident) {
            val parts = ident.split('.')
            if (parts.size != 2) return null
            val objName = parts[0]
            val propName = parts[1]
            val matches = mutableListOf<Long>()
            ktFile.accept(object : KtTreeVisitorVoid() {
                override fun visitObjectDeclaration(declaration: KtObjectDeclaration) {
                    super.visitObjectDeclaration(declaration)
                    if (declaration.name == objName) {
                        declaration.declarations.filterIsInstance<KtProperty>()
                            .filter { it.name == propName }
                            .mapNotNull(::parseLongInit)
                            .forEach { matches.add(it) }
                    }
                }
            })
            return matches.singleOrNull()
        }

        // Unqualified name: bail out if shadowed by a local declaration, parameter, loop/catch var, or lambda param
        if (enclosingFn.valueParameters.any { it.name == ident }) return null
        var shadowedLocally = false
        enclosingFn.bodyExpression?.accept(object : KtTreeVisitorVoid() {
            override fun visitProperty(property: KtProperty) {
                super.visitProperty(property)
                if (property.name == ident) shadowedLocally = true
            }

            override fun visitForExpression(expression: KtForExpression) {
                super.visitForExpression(expression)
                if (expression.loopParameter?.name == ident) shadowedLocally = true
            }

            override fun visitCatchSection(catchClause: KtCatchClause) {
                super.visitCatchSection(catchClause)
                if (catchClause.catchParameter?.name == ident) shadowedLocally = true
            }

            override fun visitLambdaExpression(lambdaExpression: KtLambdaExpression) {
                super.visitLambdaExpression(lambdaExpression)
                val params = lambdaExpression.valueParameters
                if (params.any { it.name == ident } || (params.isEmpty() && ident == "it")) {
                    shadowedLocally = true
                }
            }

            override fun visitNamedFunction(function: KtNamedFunction) {
                super.visitNamedFunction(function)
                if (function !== enclosingFn && function.valueParameters.any { it.name == ident }) {
                    shadowedLocally = true
                }
            }
        })
        if (shadowedLocally) return null

        // Check enclosing object(s) from innermost to outermost, then top-level declarations
        var cur = enclosingFn.parent
        while (cur != null) {
            if (cur is KtObjectDeclaration) {
                val localMatches = cur.declarations.filterIsInstance<KtProperty>()
                    .filter { it.name == ident }
                    .mapNotNull(::parseLongInit)
                if (localMatches.isNotEmpty()) return localMatches.singleOrNull()
            }
            cur = cur.parent
        }

        val topLevelMatches = ktFile.declarations.filterIsInstance<KtProperty>()
            .filter { it.name == ident }
            .mapNotNull(::parseLongInit)
        return topLevelMatches.singleOrNull()
    }
}
