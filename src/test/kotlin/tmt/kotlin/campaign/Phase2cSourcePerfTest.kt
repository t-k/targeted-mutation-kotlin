package tmt.kotlin.campaign

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.api.parallel.ResourceLock
import org.junit.jupiter.api.parallel.Resources
import tmt.kotlin.ast.MutationCatalog
import tmt.kotlin.model.*
import java.io.File

class Phase2cSourcePerfTest {
    @Test fun groupsWholeFilesByDescendingLoad() {
        val candidates = listOf(1, 3, 2).flatMap { n ->
            val candidate = MutationCatalog.discover("$n.kt", "fun f() = 'a'..'z'", MutationProfile.FULL)
                .first.first { it.rule == "range-boundary" }
            List(n) { candidate }
        }
        assertEquals(listOf(2, 1), sourceBuckets(candidates.filter { it.file == "3.kt" }, 2).map { it.size })
        val buckets = sourceBuckets(candidates, 2)
        assertEquals(listOf(3, 3), buckets.map { it.size })
        assertEquals(candidates.groupingBy { it.file }.eachCount(), buckets.flatten().groupingBy { it.file }.eachCount())
        assertTrue(buckets[0].none { a -> buckets[1].any { it.file == a.file } })
    }

    @ResourceLock(Resources.SYSTEM_PROPERTIES)
    @Test fun sourceReachabilityAndWarmReuse(@TempDir tmp: File) {
        val previous = System.setProperty("user.home", tmp.absolutePath)
        try {
            verifyCampaign(tmp)
        } finally {
            System.setProperty("user.home", previous)
        }
    }

    private fun verifyCampaign(tmp: File) {
        val root = tmp.resolve("project").apply { mkdirs() }
        root.resolve("settings.gradle.kts").writeText("rootProject.name = \"phase2c\"")
        root.resolve("build.gradle.kts").writeText("")
        val log = tmp.resolve("runs")
        val source = root.resolve("src/main/kotlin/Calc.kt").apply { parentFile.mkdirs() }
        source.resolveSibling("Probe.kt").writeText("fun probe(x: Int) = x < 7")
        val options = CampaignOptions(root, profile = MutationProfile.FULL, usePersistentWorkers = false,
            useWarmWorkspace = true, includeRules = setOf("comparison-boundary", "range-boundary"))
        fun run(body: String, trace: String) = run {
            source.writeText(body)
            root.resolve("gradlew").apply {
                writeText("""
                    #!/bin/sh
                    set -eu
                    mkdir -p build/test-results/test
                    if [ "${'$'}{TMT_KOTLIN_MODE:-}" = trace ]; then
                      gate=$(sed -n 's/.*markReached(\([0-9]*\)).*/\1/p' src/main/kotlin/Calc.kt)
                      obs="${'$'}TMT_KOTLIN_OBS_DIR/obs.tsv"
                      printf '1\t0\t0\t0\t0\t\t\t\t\t\tfalse\tfalse\t\t0\n' > "${'$'}obs"
                      $trace
                    else
                      if test -f build/compiled; then echo warm; else echo cold; fi >> '$log'
                      pwd >> '$log'
                      touch build/compiled
                    fi
                    echo '<testsuite><testcase classname="Case" name="boundary"/></testsuite>' > build/test-results/test/TEST-Case.xml
                """.trimIndent())
                setExecutable(true)
            }
            CampaignEngine().run(options)
        }
        val block = "fun f(): CharRange {return 'a'..'z'}"
        val unused = run(block, ":")
        assertEquals(0, unused.counts.sourceRuns)
        val finding = unused.findings.single { it.rule == "range-boundary" }
        assertEquals(FindingStatus.UNREACHED, finding.status)
        assertEquals(EvidenceTag.OBSERVED, finding.evidence)
        val hit = """printf '%s\t1\t0\t0\t0\t\t\t\t\t\tfalse\tfalse\tCase.boundary\t0\n' "${'$'}gate" >> "${'$'}obs" """
        for ((body, trace) in listOf(block to hit, block to hit,
            "fun f(): CharRange { contract { }; return 'a'..'z' }" to "test -z \"\$gate\"",
            "fun f(): CharRange { contract({}); return 'a'..'z' }" to "test -z \"\$gate\"",
            "val chars = 'a'..'z'" to "test -z \"\$gate\"",
            "fun f(x: CharRange = 'a'..'z') {}" to "test -z \"\$gate\"",
            block to "if test -n \"\$gate\"; then echo \"Execution failed for task ':compileKotlin'. Compilation error: unresolved reference markReached\"; exit 1; fi",
            block to "echo broken >> \"\$obs\"")) {
            val result = run(body, trace)
            assertEquals(1, result.counts.sourceRuns, body)
            assertEquals(FindingStatus.SOURCE_SURVIVOR, result.findings.single { it.rule == "range-boundary" }.status)
        }
        val lines = log.readLines()
        assertEquals("cold", lines[0])
        assertEquals("warm", lines[2])
        assertEquals(lines[1], lines[3])
        assertTrue(File(lines[1]).name.startsWith("source-slot-"))
    }
}
