package tmt.kotlin.campaign

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.MethodSource
import tmt.kotlin.ast.MutationCatalog
import tmt.kotlin.model.EvidenceTag
import tmt.kotlin.model.Finding
import tmt.kotlin.model.FindingStatus
import tmt.kotlin.model.MutationProfile
import tmt.kotlin.runner.ProjectDiscovery
import java.io.File

/**
 * Executes every row of `verification/pict/v039-run-guards.tsv` against real project layouts and checkpoint files:
 * when a campaign refuses to run a mixed JVM and KMP build, and when it refuses to write a baseline from a checkpoint.
 */
class V039RunGuardsPictTest {
    data class Row(val cells: Map<String, String>) {
        operator fun get(factor: String): String = cells.getValue(factor)
        override fun toString(): String = cells.entries.joinToString(" ") { (factor, value) -> "$factor=$value" }
    }

    @Test
    fun `table contains all required rows`() {
        val table = readTable("v039-run-guards.tsv")
        val seed = readTable("v039-run-guards.seed.tsv")
        assertTrue(seed.size > 1)
        assertEquals(emptyList<List<String>>(), seed.filter { it !in table })
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("rows")
    fun `mixed builds need an explicit module or task`(row: Row, @TempDir root: File) {
        createLayout(root, row)
        val module = when {
            row["ModuleFlag"] == "unset" -> null
            row["JvmModule"] != "none" -> ":server"
            row["KmpModule"] != "none" -> ":shared"
            else -> ":app"
        }
        val options = CampaignOptions(
            rootDir = root,
            modulePath = module,
            gradleTask = if (row["TaskFlag"] == "set") "check" else null,
            androidE2E = row["AndroidE2E"] == "on",
        )
        val project = ProjectDiscovery.discover(root, options.modulePath, explicitGradleTask = options.gradleTask)

        val isMixed = module == null && row["JvmModule"] != "none" && row["KmpModule"] != "none"
        assertEquals(isMixed, project.hasMixedJvmAndKmpModules)
        assertEquals(if (isMixed) "JVM: :server; KMP: :shared" else null, project.mixedModuleSummary)
        val isRefused = isMixed && options.gradleTask == null && !options.androidE2E
        assertEquals(isRefused, refusal { CampaignEngine().requireSingleTestTask(project, options) } != null)
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("rows")
    fun `baselines are written only from verified checkpoints`(row: Row, @TempDir tmp: File) {
        val candidates = MutationCatalog.discover("Lib.kt", "fun f(x: Int): Boolean = x > 0\n", MutationProfile.TARGETED).first
        assertTrue(candidates.size > 1)
        val file = tmp.resolve("cp.jsonl")
        val writer = CheckpointJournal(
            file,
            when (row["Header"]) {
                "missing" -> null
                "mismatched" -> "other"
                else -> "current"
            },
        )
        val (recorded, status) = when (row["Verdicts"]) {
            "none" -> emptyList<tmt.kotlin.model.MutationCandidate>() to FindingStatus.KILLED
            "incomplete" -> candidates to FindingStatus.NOT_EVALUATED
            "partial" -> candidates.take(1) to FindingStatus.INPUT_GAP
            else -> candidates to FindingStatus.KILLED
        }
        // A verdict outside the scope creates the file, header included, and never counts as reused.
        for ((id, verdict) in listOf("out-of-scope" to FindingStatus.KILLED) + recorded.map { it.id to status }) {
            writer.append(Finding(id = id, status = verdict, evidence = EvidenceTag.OBSERVED, file = "Lib.kt", line = 1, column = 1, rule = "r", expression = "e", mutation = "m", timedOut = row["Verdicts"] == "timeouts"))
        }
        if (row["Header"] == "stale_section") file.appendText("#tmt-context:other\n")
        val isReportOnly = row["Mode"] == "report_only"
        val options = CampaignOptions(
            rootDir = tmp,
            checkpointFile = file,
            writeBaselineFile = if (row["WriteBaseline"] == "yes") tmp.resolve("baseline.json") else null,
            reportOnly = isReportOnly,
        )

        val message = refusal {
            CampaignEngine().requireBaselineWritableFrom(CheckpointJournal(file, "current").loadCompletedWithDiagnostics(), candidates, options)
        }

        // Verdicts of a mismatched checkpoint are discarded, so a normal run starts fresh instead of reusing them.
        // `killed` timeouts of an unverified checkpoint are evaluated again (`timeouts`), so they are not reused either.
        val reusesVerdicts = row["Verdicts"] in setOf("partial", "all") && row["Header"] != "mismatched"
        val isRefused = row["WriteBaseline"] == "yes" && row["Header"] != "current" && (isReportOnly || reusesVerdicts)
        assertEquals(isRefused, message != null, "$message")
    }

    private fun createLayout(root: File, row: Row) {
        fun write(path: String, content: String) = root.resolve(path).apply { parentFile.mkdirs() }.writeText(content)
        val modules = mutableListOf<String>()
        fun module(name: String, script: String, source: String) {
            modules.add("\":$name\"")
            write("$name/build.gradle.kts", script)
            write("$name/$source", "")
        }
        write("gradle/libs.versions.toml", "[plugins]\nmulti = { id = \"org.jetbrains.kotlin.multiplatform\", version = \"2.0.21\" }\n")
        when (row["JvmModule"]) {
            "kotlin" -> module("server", "plugins { kotlin(\"jvm\") }", "src/main/kotlin/Server.kt")
            "java_only" -> module("server", "plugins { java }", "src/main/java/Server.java")
            "kotlin_tests" -> module("server", "plugins { kotlin(\"jvm\") }", "src/test/kotlin/ServerTest.kt")
            "java_tests" -> module("server", "plugins { java }", "src/test/java/ServerTest.java")
        }
        when (row["KmpModule"]) {
            "common_main" -> module("shared", "plugins { id(\"kmp-conventions\") }", "src/commonMain/kotlin/Shared.kt")
            "plugin_id" -> module("shared", "plugins { kotlin(\"multiplatform\") }", "src/jvmMain/kotlin/Shared.kt")
            "catalog_alias" -> module("shared", "plugins { alias(libs.plugins.multi) }", "src/jvmMain/kotlin/Shared.kt")
        }
        if (row["AndroidModule"] == "app") {
            module("app", "plugins { id(\"com.android.application\") }", "src/main/kotlin/App.kt")
        }
        write("settings.gradle.kts", "include(${modules.joinToString(", ")})\n")
    }

    private fun refusal(block: () -> Unit): String? = try {
        block()
        null
    } catch (e: IllegalArgumentException) {
        e.message
    }

    companion object {
        @JvmStatic
        fun rows(): List<Row> {
            val lines = File("verification/pict/v039-run-guards.tsv").readLines().filter { it.isNotBlank() }.map { it.split('\t') }
            return lines.drop(1).map { Row(lines.first().zip(it).toMap()) }
        }

        private fun readTable(name: String): List<List<String>> =
            File("verification/pict/$name").readLines().filter { it.isNotBlank() }.map { it.split('\t') }
    }
}
