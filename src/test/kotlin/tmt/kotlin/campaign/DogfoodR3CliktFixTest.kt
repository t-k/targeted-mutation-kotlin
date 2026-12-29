package tmt.kotlin.campaign

import kotlinx.serialization.json.*
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import tmt.kotlin.ast.MutationCatalog
import tmt.kotlin.cli.CliApp
import tmt.kotlin.model.FindingStatus
import tmt.kotlin.model.MutationProfile
import tmt.kotlin.report.Reporters
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.PrintStream

class DogfoodR3CliktFixTest {
    private fun runCampaign(root: File, tests: Boolean) = with(root) {
        resolve("settings.gradle.kts").writeText("include(\":lib\")")
        resolve("build.gradle.kts").writeText("")
        resolve("lib/src/main/kotlin/A.kt").apply {
            parentFile.mkdirs()
            writeText("fun f(x: Int) = x < 1\nfun range() = 'a'..'z'")
        }
        resolve("lib/build.gradle.kts").writeText("")
        resolve("gradlew").apply {
            writeText("""
                #!/bin/sh
                set -eu
                mkdir -p lib/build/test-results/test
                if $tests; then
                  if [ "${'$'}{TMT_KOTLIN_MODE:-}" = trace ]; then
                    printf '1\t1\t1\t1\t1\t\t\t\t\t\tfalse\tfalse\t\t0\n' > "${'$'}TMT_KOTLIN_OBS_DIR/obs.tsv"
                  fi
                  echo '<testsuite><testcase classname="Case" name="test"/></testsuite>' > lib/build/test-results/test/TEST-Case.xml
                else
                  echo '> Task :lib:test NO-SOURCE'
                fi
            """.trimIndent())
            setExecutable(true)
        }
        CampaignEngine().run(CampaignOptions(root, modulePath = ":lib", profile = MutationProfile.FULL,
            includeRules = setOf("comparison-boundary", "range-boundary"), usePersistentWorkers = false,
            auditCount = if (tests) 1 else 0))
    }

    @Test fun emptyBaseline(@TempDir root: File) {
        val report = runCampaign(root, false)
        assertEquals(setOf("comparison-boundary", "range-boundary"), report.findings.map { it.rule }.toSet())
        assertTrue(report.findings.all { it.status == FindingStatus.UNREACHED && "--gradle-task" in it.detail.orEmpty() }, report.findings.toString())
        val json = Json.parseToJsonElement(Reporters.formatJson(report)).jsonObject
        assertTrue(json.getValue("warnings").jsonArray.any { "--gradle-task" in it.jsonPrimitive.content })
    }

    @Test fun stringOperands() {
        val source = """
            fun f(xs: Set<String>, b: Any, a: Int) {
                "a" + b
                "abc".drop(1) + b
                xs + "x"
                a + 1
            }
        """.trimIndent()
        val candidates = MutationCatalog.discover("A.kt", source, MutationProfile.FULL, includeRules = setOf("arithmetic-operator")).first
        assertEquals(listOf("xs + \"x\"", "a + 1"), candidates.map { it.expression })
    }

    @Test fun auditProgress() {
        val output = ByteArrayOutputStream()
        val reporter = CliApp.ThrottledProgressReporter(PrintStream(output)) { 1000L }
        reporter.onProgress("Auditing A")
        reporter.onProgress("Auditing B")
        assertEquals(listOf("[tmt] Auditing A", "[tmt] Auditing B"), output.toString().trim().lines())
    }

    @Test fun auditMatches(@TempDir root: File) {
        val report = runCampaign(root, true)
        assertEquals(1, report.counts.auditRuns, report.findings.toString())
        val json = Json.parseToJsonElement(Reporters.formatJson(report)).jsonObject
        assertEquals(1, json.getValue("counts").jsonObject.getValue("audit_matched").jsonPrimitive.int)
    }
}
