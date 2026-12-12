package tmt.kotlin.campaign

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import tmt.kotlin.ast.LineRange
import tmt.kotlin.model.*
import java.io.File

class ReviewV037Test {
    private val engine = CampaignEngine()

    @Test
    fun pruningMatrix() {
        val rows = File("verification/pict/v037.tsv").readLines().drop(1)
        assertTrue(rows.isNotEmpty())
        for (row in rows) {
            val (operator, purity, bits, diff) = row.split('\t')
            val kind = if (operator == "AND") ProbeKind.LOGICAL_AND else ProbeKind.LOGICAL_OR
            val logic = ProbeSpec(1, kind, constraintTag = purity.takeUnless { it == "unknown" }, mutantCode = "logic:lhs")
            val safe = bits == "1" || (bits in setOf("4", "5") && purity in setOf("pure-rhs", "pure-both"))
            assertEquals(safe, engine.isObservationEquivalent(logic, SiteObservation(1, 2, bits.toInt())), row)
            val threshold = ProbeSpec(1, ProbeKind.INT_CONST_COMPARISON, ComparisonOp.LT, rhsLongLiteral = 1, mutantCode = "thresh:2")
            val distance = when (diff) { "near" -> 0L; "far" -> 1L; else -> null }
            val obs = SiteObservation(1, 1, minNonNegativeDiff = distance, minFloatGtRhs = if (distance == null) 1.5 else null)
            assertEquals(diff == "far", engine.isObservationEquivalent(threshold, obs), row)
        }
    }

    @Test
    fun computedPropertiesAndMixedComparisonsAreReplayed() {
        val source = """
            var calls = 0
            val recorded: Boolean get() { calls++; return true }
            fun check(enabled: Boolean) = enabled && recorded
            fun limit(x: Double) = x < 1
        """.trimIndent()
        val candidates = tmt.kotlin.ast.MutationCatalog.discover("A.kt", source, MutationProfile.FULL).first
        val logic = candidates.single { it.probeSpec?.mutantCode == "logic:lhs" }.probeSpec!!
        assertFalse(engine.isObservationEquivalent(logic, SiteObservation(logic.siteId, 1, orderMask = 4)))
        val mixed = candidates.single { it.mutation == "x < 2" }.probeSpec!!
        assertFalse(engine.isObservationEquivalent(mixed, SiteObservation(mixed.siteId, 1, orderMask = 4, minFloatGtRhs = 1.5)))
    }

    private fun project(root: File): File {
        root.mkdirs()
        root.resolve("build.gradle.kts").writeText("")
        return root.resolve("src/main/kotlin/A.kt").apply {
            parentFile.mkdirs()
            writeText("fun a(x: Int) = x < 1\n\nfun b(x: Int) = x < 3\n")
        }
    }

    @Test
    fun nestedDiffAndScopedUndo(@TempDir repo: File) {
        fun git(vararg args: String) {
            val proc = ProcessBuilder("git", *args).directory(repo).inheritIO().start()
            assertEquals(0, proc.waitFor())
        }
        val root = repo.resolve("backend")
        val file = project(root)
        val other = file.resolveSibling("B.kt").apply { writeText("val c = 1\n") }
        git("init", "-q")
        git("add", ".")
        git("-c", "user.name=Test", "-c", "user.email=test@example.org", "-c", "commit.gpgsign=false", "commit", "-qm", "base")
        file.writeText(file.readText().replace("< 1", "< 2").replace("< 3", "< 4"))
        other.writeText("val c = 2\n")
        val rel = file.relativeTo(root).invariantSeparatorsPath
        val opts = CampaignOptions(root, sinceRev = "HEAD", undoChanges = true)
        fun candidates(o: CampaignOptions) = engine.discoverCandidates(o).second
        assertTrue(candidates(opts).any { it.rule == "comparison-boundary" })
        assertEquals(3, candidates(opts).count { it.rule == "git-revert" })
        val scoped = opts.copy(lineFilters = mapOf(rel to listOf(LineRange(3, 3))), includeRules = setOf("git-revert"))
        val undo = candidates(scoped).single()
        assertEquals(rel, undo.file)
        assertEquals(3, undo.span.startLine)
        assertEquals("fun b(x: Int) = x < 3", undo.replacementText)
        assertTrue(candidates(opts.copy(excludeRules = setOf("git-revert"))).none { it.rule == "git-revert" })
        assertTrue(candidates(opts.copy(includeRules = setOf("comparison-boundary"))).all { it.rule == "comparison-boundary" })
    }

    @Test
    fun reportOnlyEnforcesReachability(@TempDir root: File) {
        project(root)
        val cp = root.resolve("partial.jsonl")
        val opts = CampaignOptions(root, checkpointFile = cp, reportOnly = true, requireReached = true)
        val journal = CheckpointJournal(cp)
        for (c in engine.discoverCandidates(opts).second) {
            journal.append(Finding(c.id, FindingStatus.UNREACHED, EvidenceTag.STATIC, c.file, c.span.startLine, 1,
                rule = c.rule, expression = c.expression, mutation = c.mutation))
        }
        assertEquals(0, engine.run(opts.copy(requireReached = false)).exitCode)
        assertThrows(IllegalStateException::class.java) { engine.run(opts) }
    }
}
