package tmt.kotlin.cli

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.MethodSource
import org.junit.jupiter.params.provider.ValueSource
import tmt.kotlin.PictRow
import tmt.kotlin.PictTable
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.PrintStream

class ConfigStrictnessTest {
    @Test
    fun `table contains all required rows`() = PictTable.assertContainsRequiredRows("config-strictness")

    @ParameterizedTest(name = "{0}")
    @MethodSource("rows")
    fun `list applies valid settings and exits 1 on any mistake`(row: PictRow, @TempDir root: File) {
        val section = when (row["Section"]) {
            "top" -> ""
            "other_language" -> "[rust]\n"
            "unknown" -> "[playwright]\n"
            else -> "[${row["Section"]}]\n"
        }
        val config = section + DEFECTS.getValue(row["Defect"]) + "\n"
        createProject(root)
        if (row["FileName"] != "tmt") root.resolve(".tmt.toml").writeText(config)
        if (row["FileName"] != "dot_tmt") root.resolve("tmt.toml").writeText(config)

        val (code, out, err) = runList(root, isAndroid = row["Runner"] == "android_e2e")

        val isMistakeReported = when {
            row["Defect"] == "none" -> false
            // An array that never ends would hide the sections after it, whoever owns it.
            // Control characters could disguise them, so they are rejected everywhere.
            row["Section"] == "other_language" -> row["Defect"] in setOf("unterminated_array", "bidi_control")
            else -> true
        }
        if (row["FileName"] == "both" || row["Section"] == "unknown" || isMistakeReported) {
            assertEquals(1, code, err)
            assertTrue(err.startsWith("Error: "), err)
            assertEquals("", out)
        } else {
            assertEquals(0, code, err)
            assertTrue("Kept.kt" in out, out)
            val applies = row["Defect"] == "none" && row["Section"] in setOf("top", "kotlin", row["Runner"])
            assertEquals(!applies, "Excluded.kt" in out, out)
        }
    }

    @Test
    fun `sections override the top level in a fixed order`() {
        val toml = """
            timeout = 10
            build_timeout = 10
            kill_grace = 0
            exclude = ["top"]

            [jvm]
            timeout = 30
            exclude = ["jvm"]

            [kotlin]
            timeout = 20
            build_timeout = 20
            exclude = ["kotlin"]

            [android_e2e]
            timeout = 40
        """.trimIndent()
        val jvm = ConfigLoader.parse(toml, runnerSection = "jvm")
        assertEquals(listOf<Long?>(30L, 20L, 0L), listOf(jvm.timeoutSeconds, jvm.buildTimeoutSeconds, jvm.killGraceSeconds))
        assertEquals(listOf("top", "kotlin", "jvm"), jvm.excludeGlobs)
        assertEquals(40L, ConfigLoader.parse(toml, runnerSection = "android_e2e").timeoutSeconds)
        assertEquals(20L, ConfigLoader.parse(toml).timeoutSeconds)
    }

    @ParameterizedTest
    @ValueSource(strings = ["rust", "c", "go", "swift", "python", "ts", "fstar", "swift.xcode", "rust.\"a b\""])
    fun `sections of other tools are skipped whatever they contain`(section: String) {
        val cfg = ConfigLoader.parse(
            "jobs = 2\n[$section]\njobs = \"many\"\nmatrix = [\n  [\"a\"],\n  [\"b\"]\n]\nscript = \"\"\"\n[nowhere]\nx\n\"\"\"\nnote = '''one line'''\ntext = '''\n[nowhere]\n'''\n" +
                "[[$section]]\nfoo = 1\n[kotlin]\ntimeout = 5\n",
        )
        assertEquals(2, cfg.jobs)
        assertEquals(5L, cfg.timeoutSeconds)
    }

    @ParameterizedTest
    @ValueSource(
        strings = [
            "timeout = 0", "timeout = -1", "build_timeout = 0", "kill_grace = -1", "infra_retries = -1", "infra_retries = two",
            "jobs = 0", "jobs = 99999999999", "timeout = 99999999999999999999", "timeout = 1__0",
            "exclude = \"**/gen/**\"", "exclude = [\"a\"] trailing", "exclude = [\"a\",, \"b\"]", "exclude = [\"a\"]]", "exclude = [\"a\"",
            "exclude = [\"a\",\n[jvm]\njobs = 1", "[rust]\nx = [\"a\"\n[kotlin]\njobs = 1", "[rust]\nx = \"\"\"\n[kotlin]\njobs = 1",
            "module = \":app", "module = \":app\" \":lib\"", "module = [\":app\"]", "= 5", "[jvm", "[]", "[jvm]]", "[[jvm]",
            "[jvm]\nprofile = \"ful\"", "profile = \"\"",
        ],
    )
    fun `malformed settings are rejected`(toml: String) {
        assertThrows(IllegalArgumentException::class.java) { ConfigLoader.parse(toml, runnerSection = "jvm") }
    }

    @Test
    fun `valid spellings keep working`() {
        val cfg = ConfigLoader.parse(
            "\uFEFFmutators = 'Full' # comment\ntimeout = 1_000\nmodule = :app\nafter_failed_trial = \"echo \\\"x\\\" # no comment\"\n" +
                "exclude = [\n  \"a\", # first\n  'b]',\n]\ninclude = []\nfail_on_gaps = false\n",
        )
        assertEquals("Full", cfg.profile)
        assertEquals(1_000L, cfg.timeoutSeconds)
        assertEquals(":app", cfg.module)
        assertEquals("echo \"x\" # no comment", cfg.afterFailedTrial)
        assertEquals(listOf("a", "b]"), cfg.excludeGlobs)
        assertEquals(false, cfg.failOnGaps)
    }

    @Test
    fun `quotes, comment marks, brackets, and equals signs inside strings are plain text`() {
        val cfg = ConfigLoader.parse(
            "test = 'a=b\"#c' # comment\ngradle_task = \"it's # fine\"\nexclude = ['x\"]', \"y']\",\n 'z']\njobs = 3\n",
        )
        assertEquals("a=b\"#c", cfg.testFilter)
        assertEquals("it's # fine", cfg.gradleTask)
        assertEquals(listOf("x\"]", "y']", "z"), cfg.excludeGlobs)
        assertEquals(3, cfg.jobs)
    }

    @Test
    fun `scalars and arrays decode basic strings the same way`() {
        val encoded = """a\"b\\c\t\u00e9\U0001F600"""
        val decoded = "a\"b\\c\t\u00e9\uD83D\uDE00"
        val cfg = ConfigLoader.parse("test = \"$encoded\"\ngradle_task = 'd\\e'\nexclude = [\"$encoded\", 'd\\e']\n")
        assertEquals(decoded to "d\\e", cfg.testFilter to cfg.gradleTask)
        assertEquals(listOf(decoded, "d\\e"), cfg.excludeGlobs)
        for (escape in listOf("\\q", "\\d", "\\ ", "\\'", "\\u12", "\\u12G4", "\\uD800", "\\U00110000", "\\U0001F60", "\\u0000", "\\u202E", "\\")) {
            for (setting in listOf("test = \"x$escape\"", "exclude = [\"x$escape\"]")) {
                val message = messageOf("jobs = 1\n$setting\n")
                assertTrue(".tmt.toml:2" in message, "$setting: $message")
            }
        }
    }

    @ParameterizedTest
    @CsvSource(
        "'jobs = 1|jobs = 2', 2, 'line 1'",
        "'[kotlin]|exclude = [\"a\"]||exclude = [\"b\"]', 4, 'line 2'",
        "'profile = \"full\"|mutators = \"full\"', 2, 'line 1'",
        "'[android_e2e]|variant = \"a\"|android_variant = \"b\"', 3, 'line 2'",
        "'test = \"a\"|\"test_filter\" = \"b\"', 2, 'line 1'",
        "'[kotlin]|jobs = 1|[jvm]|[kotlin]', 4, 'line 1'",
        "'[jvm]|[\"jvm\"]', 2, 'line 1'",
        "'jobs = 1|[[kotlin]]|jobs = 2', 2, 'array of tables'",
    )
    fun `redefinitions are rejected with the file and line`(toml: String, line: Int, detail: String) {
        val message = messageOf(toml.replace('|', '\n'))
        assertTrue(".tmt.toml:$line" in message && detail in message, message)
    }

    @Test
    fun `a section may still override a key of an outer level, whatever its spelling`() {
        val toml = "profile = \"full\"\n[kotlin]\nmutators = \"conventional\"\n[jvm]\nprofile = \"targeted\"\n"
        assertEquals("conventional", ConfigLoader.parse(toml).profile)
        assertEquals("targeted", ConfigLoader.parse(toml, runnerSection = "jvm").profile)
    }

    @ParameterizedTest
    @ValueSource(
        strings = [
            "x = \"\"\"\n[kotlin]\njobs = 9\n\"\"\"",
            "x = '''\n[kotlin]\njobs = 9\n'''",
            "\"a=b\" = \"\"\"\n[kotlin]\njobs = 9\n\"\"\"",
            "x = { y = \"\"\"\n[kotlin]\njobs = 9\n\"\"\" }",
            "x = [\n\"\"\"\n[kotlin]\njobs = 9\n\"\"\",\n]",
            "x = \"\"\"a \\\"\"\"\n[kotlin]\njobs = 9\n\"\"\"",
            "x = \"\"\"a\"\"\"\"\"",
            "x = \"it's [kotlin] # = \" # \"\"\"",
            "x = 1\nx = 2",
        ],
    )
    fun `strings of other tools never leak a section`(body: String) {
        for (header in listOf("[rust]", "[\"rust\"]", "['rust']", "[rust.\"a]b\"]", "[[rust.\"a=b\"]]")) {
            val cfg = ConfigLoader.parse("$header\n$body\n[kotlin]\ntimeout = 5\n")
            assertEquals(null to 5L, cfg.jobs to cfg.timeoutSeconds, header)
        }
    }

    @Test
    fun `rule names of the inactive runner section are checked`() {
        val toml = "[android_e2e]\nexclude_rules = [\"integer-literl\"]\n"
        for (active in listOf(null, "jvm", "android_e2e")) {
            val message = assertThrows(IllegalArgumentException::class.java) { ConfigLoader.parse(toml, runnerSection = active) }.message!!
            assertTrue("integer-literl" in message && ".tmt.toml:2" in message, message)
        }
        val valid = "[android_e2e]\nexclude_rules = [\"integer-literal\"]\n"
        assertEquals(emptySet<String>(), ConfigLoader.parse(valid, runnerSection = "jvm").excludeRules.toSet())
    }

    @ParameterizedTest
    @ValueSource(ints = [0x00, 0x01, 0x0B, 0x1B, 0x7F, 0x85, 0x9F, 0x061C, 0x200E, 0x200F, 0x202A, 0x202E, 0x2066, 0x2069])
    fun `control and bidirectional characters are rejected everywhere`(code: Int) {
        val c = code.toChar()
        for (toml in listOf("$c", "a = 1 # $c", "module = \"$c\"", "exclude = ['$c']", "[rust]\nx = \"$c\"")) {
            val text = "jobs = 1\n$toml\n"
            val message = messageOf(text)
            assertTrue("U+%04X".format(code) in message, message)
            assertTrue(".tmt.toml:${text.substringBefore(c).count { it == '\n' } + 1}" in message, message)
            assertFalse(c in message, "The message must not repeat the character")
        }
    }

    @Test
    fun `tabs, line endings, and visible Unicode are accepted`() {
        val cfg = ConfigLoader.parse("jobs\t=\t3\r\nmodule = \":\u65E5\u672C\"\r\n[kotlin]\r\ntimeout = 5\r\n")
        assertEquals(Triple(3, ":\u65E5\u672C", 5L), Triple(cfg.jobs, cfg.module, cfg.timeoutSeconds))
        assertEquals(3, ConfigLoader.parse("jobs = 3 # no line break at the end").jobs)
    }

    private fun messageOf(toml: String): String =
        assertThrows(IllegalArgumentException::class.java) { ConfigLoader.parse(toml) }.message!!

    @Test
    fun `devices of a section replace the shared list`() {
        val toml = "devices = [\"a\", \"b\"]\n[android_e2e]\ndevices = [\"c\"]\n"
        assertEquals(listOf("a", "b"), ConfigLoader.parse(toml, runnerSection = "jvm").androidDevices)
        assertEquals(listOf("c"), ConfigLoader.parse(toml, runnerSection = "android_e2e").androidDevices)
    }

    @Test
    fun `errors name the section and the malformed line`() {
        fun message(toml: String) = assertThrows(IllegalArgumentException::class.java) { ConfigLoader.parse(toml) }.message!!
        assertTrue("Unknown key 'job' in [jvm] at .tmt.toml:2" in message("[jvm]\njob = 1\n"))
        assertTrue("Unknown key 'job' at .tmt.toml:1" in message("job = 1\n"))
        assertEquals("Invalid line at .tmt.toml:2: '= 5' (expected key = value).", message("jobs = 1\n= 5\n"))
        assertEquals("Invalid line at .tmt.toml:1: '= = 5' (expected key = value).", message("= = 5\n"))
        assertTrue("U+0001 at .tmt.toml:1" in message("\u0001jobs = 1\n"))
    }

    @Test
    fun `errors name the file and line and no-config skips the check`(@TempDir root: File) {
        createProject(root)
        root.resolve("tmt.toml").writeText("jobs = 2\nprofil = \"full\"\n")
        val (code, _, err) = runList(root)
        assertEquals(1, code)
        assertTrue("tmt.toml:2" in err && ".tmt.toml" !in err && "Did you mean 'profile'?" in err, err)

        root.resolve("tmt.toml").writeText("profile = \"ful\"\n")
        val badProfile = runList(root)
        assertEquals(1, badProfile.first)
        assertTrue("'ful'" in badProfile.third && "targeted, conventional, full, source-only" in badProfile.third, badProfile.third)

        assertEquals(0, runList(root, "--no-config").first)
    }

    private fun createProject(root: File) {
        root.resolve("settings.gradle.kts").writeText("rootProject.name = \"demo\"\n")
        root.resolve("build.gradle.kts").writeText("plugins { kotlin(\"jvm\") }\n")
        val sources = root.resolve("src/main/kotlin").apply { mkdirs() }
        sources.resolve("Kept.kt").writeText("fun kept(x: Int): Boolean = x > 0\n")
        sources.resolve("Excluded.kt").writeText("fun excluded(x: Int): Boolean = x > 0\n")
        assertFalse(root.resolve("tmt.toml").exists())
    }

    private fun runList(root: File, vararg extra: String, isAndroid: Boolean = false): Triple<Int, String, String> {
        val out = ByteArrayOutputStream()
        val err = ByteArrayOutputStream()
        val args = listOf("list", "--root", root.path) + extra + (if (isAndroid) listOf("--android-e2e") else emptyList())
        val code = CliApp.run(args.toTypedArray(), PrintStream(out), PrintStream(err), workingDir = root)
        return Triple(code, out.toString(Charsets.UTF_8), err.toString(Charsets.UTF_8))
    }

    companion object {
        private val DEFECTS = mapOf(
            "none" to "exclude = [\"**/Excluded.kt\"]",
            "no_equals" to "timeout 60",
            "empty_value" to "module =",
            "quoted_number" to "timeout = \"60\"",
            "zero_number" to "jobs = 0",
            "fractional_number" to "timeout = 1.5",
            "unterminated_array" to "exclude = [\"**/Excluded.kt\"",
            "unquoted_element" to "exclude = [Excluded.kt]",
            "missing_comma" to "exclude = [\"a\" \"b\"]",
            "unterminated_string" to "module = \":app",
            "unknown_key" to "exclud = [\"**/Excluded.kt\"]",
            "unknown_profile" to "profile = \"ful\"",
            "unknown_mutators" to "mutators = \"ful\"",
            "bad_boolean" to "fail_on_empty = yes",
            "huge_timeout" to "timeout = 9223372036854775807",
            "invalid_escape" to "after_failed_trial = \"echo \\q\"",
            "duplicate_key" to "jobs = 1\njobs = 2",
            "duplicate_alias" to "profile = \"full\"\nmutators = \"targeted\"",
            "unknown_rule" to "exclude_rules = [\"integer-literl\"]",
            "bidi_control" to "module = \":a\u202Epp\"",
        )

        @JvmStatic
        fun rows() = PictTable.rows("config-strictness")
    }
}
