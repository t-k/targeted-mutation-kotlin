package tmt.kotlin.ast

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import tmt.kotlin.model.MutationProfile
import tmt.kotlin.model.ProbeKind

class Phase2bCatalogPromotionTest {
    private fun verify(rule: String, source: String, kind: ProbeKind?, count: Int = 1) {
        for (profile in listOf(MutationProfile.FULL, MutationProfile.SOURCE_ONLY)) {
            val candidates = MutationCatalog.discover("Example.kt", source, profile, includeRules = setOf(rule)).first
            assertEquals(count, candidates.size, source)
            for (candidate in candidates) {
                assertEquals(if (profile == MutationProfile.FULL) kind else null, candidate.probeSpec?.kind, source)
                if (candidate.probeSpec?.kind == ProbeKind.SWITCH) {
                    assertEquals(candidate.replacementText, candidate.probeSpec?.lhsExpr)
                }
            }
        }
    }

    @Test
    fun integerReceivers() {
        val rule = "remove-bitwise-not"
        for (type in listOf("Int", "Long")) verify(rule, "fun f(x: $type) = x.inv()", ProbeKind.SWITCH)
        verify(rule, "fun f(x: Flags) = x.inv()", null)
    }

    @Test
    fun independentChecks() {
        val rule = "coroutines-cancellation-check"
        verify(rule, "fun f() { ensureActive(); job.ensureActive() }", ProbeKind.SKIP_STATEMENT, 2)
        verify(rule, "fun f() = job.ensureActive()", null)
        verify(rule, "fun f() = run { ensureActive() }", null)
        verify(rule, "fun f() = isActive", null)
    }

    @Test
    fun visibilityConstants() {
        val rule = "android-view-visibility"
        verify(rule, "val x = View.VISIBLE", ProbeKind.SWITCH, 2)
        verify(rule, "val x = View.INVISIBLE", ProbeKind.SWITCH)
        verify(rule, "val x = View.GONE", ProbeKind.SWITCH)
        verify(rule, "const val x = View.GONE", null)
    }

    @Test
    fun bundleDefaults() {
        val rule = "android-bundle-default"
        fun check(call: String, kind: ProbeKind?) = verify(rule, "fun f(b: Bundle) = b.$call", kind)
        check("getBoolean(k, true)", ProbeKind.SWITCH)
        check("getBoolean(k, false)", ProbeKind.SWITCH)
        check("getInt(k, 42)", ProbeKind.SWITCH)
        check("getInt(k, 2147483647)", null)
        check("getInt(k, 1L)", null)
        verify(rule, "fun f(b: Other) = b.getInt(k, 1)", null)
    }
}
