package tmt.kotlin.cli

import tmt.kotlin.ast.MutationCatalog
import tmt.kotlin.campaign.MAX_TIMEOUT_SECONDS
import tmt.kotlin.model.MutationProfile
import java.io.File

data class ProjectConfig(
    val profile: String? = null,
    val module: String? = null,
    val androidVariant: String? = null,
    val gradleTask: String? = null,
    val testFilter: String? = null,
    val timeoutSeconds: Long? = null,
    val timeoutExplicit: Boolean = false,
    val buildTimeoutSeconds: Long? = null,
    val killGraceSeconds: Long? = null,
    val infraRetries: Int? = null,
    val jobs: Int? = null,
    val androidDevices: List<String> = emptyList(),
    val androidClearData: Boolean? = null,
    val androidRunner: String? = null,
    val includeGlobs: List<String> = emptyList(),
    val excludeGlobs: List<String> = emptyList(),
    val copyExcludes: List<String> = emptyList(),
    val checkpointFiles: List<String> = emptyList(),
    val checkpointEnv: List<String> = emptyList(),
    val excludeRules: Set<String> = emptySet(),
    val jvmArgs: List<String> = emptyList(),
    val failOnGaps: Boolean? = null,
    val failOnEmpty: Boolean? = null,
    val requireReached: Boolean? = null,
    val failOnTimeout: Boolean? = null,
    val ignoreLikelyEquivalent: Boolean? = null,
    val afterAbnormalExit: String? = null,
    val afterFailedTrial: String? = null,
)

/**
 * Minimal dependency-free parser for `.tmt.toml` / `tmt.toml` project configuration files.
 *
 * Settings apply in the order top level, `[kotlin]`, then the section of the active runner (`[jvm]` or `[android_e2e]`).
 * Sections of the other TMT tools are skipped so one `tmt.toml` can serve a polyglot repository. Anything else that
 * cannot be understood is an error: a silently dropped setting would change what the campaign verifies.
 */
object ConfigLoader {
    private val FILE_NAMES: List<String> = listOf(".tmt.toml", "tmt.toml")
    private const val LANGUAGE_SECTION = "kotlin"
    private val RUNNER_SECTIONS: Set<String> = setOf("jvm", "android_e2e")
    private val KNOWN_SECTIONS: Set<String> = RUNNER_SECTIONS + LANGUAGE_SECTION
    private val OTHER_LANGUAGE_SECTIONS: Set<String> = setOf("rust", "c", "go", "swift", "python", "ts", "fstar")

    private val KNOWN_KEYS: Set<String> = setOf(
        "profile", "mutators", "module", "android_variant", "variant", "gradle_task",
        "test", "test_filter", "timeout", "build_timeout", "kill_grace", "infra_retries",
        "jobs", "devices", "android_clear_data", "android_runner",
        "include", "exclude", "copy_exclude", "checkpoint_files", "checkpoint_env", "exclude_rules", "jvm_args",
        "fail_on_gaps", "fail_on_empty", "require_reached", "fail_on_timeout", "ignore_likely_equivalent",
        "after_abnormal_exit", "after_failed_trial",
    )

    /** Other spellings of a key; both together in one section are a duplicate. */
    private val KEY_ALIASES: Map<String, String> = mapOf("mutators" to "profile", "variant" to "android_variant", "test_filter" to "test")

    private val INTEGER = Regex("""[+-]?\d+(_\d+)*""")

    private class Entry(val section: String?, val key: String, val value: String, val line: Int)

    fun load(rootDir: File, runnerSection: String? = null): ProjectConfig {
        val files = FILE_NAMES.map { File(rootDir, it) }.filter { it.isFile }
        require(files.size <= 1) {
            "Multiple config files found in '${rootDir.path}': ${files.joinToString(", ") { it.name }}. Keep only one, or pass --no-config."
        }
        val file = files.singleOrNull() ?: return ProjectConfig()
        return parse(file.readText(), runnerSection = runnerSection, fileName = file.name)
    }

    fun parse(tomlText: String, runnerSection: String? = null, fileName: String = ".tmt.toml"): ProjectConfig {
        val entries = readEntries(tomlText, fileName)
        val activeSection = runnerSection?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
        // Settings of the inactive runner do not apply but must still be valid.
        for (inactive in RUNNER_SECTIONS - setOfNotNull(activeSection)) {
            entries.filter { it.section == inactive }.fold(ProjectConfig()) { cfg, e -> applyEntry(cfg, e, fileName) }
        }
        return listOf(null, LANGUAGE_SECTION, activeSection).distinct()
            .flatMap { section -> entries.filter { it.section == section } }
            .fold(ProjectConfig()) { cfg, e -> applyEntry(cfg, e, fileName) }
    }

    private fun readEntries(tomlText: String, fileName: String): List<Entry> {
        val entries = mutableListOf<Entry>()
        val sectionLines = mutableMapOf<String, Int>()
        var section: String? = null
        var isOtherLanguage = false
        for (statement in TomlLexer.statements(tomlText, fileName)) {
            val where = "$fileName:${statement.line}"
            if (statement.text.startsWith("[")) {
                section = readSectionHeader(statement.text, where)
                isOtherLanguage = section !in KNOWN_SECTIONS
                if (isOtherLanguage) continue
                val firstLine = sectionLines.putIfAbsent(section, statement.line)
                require(firstLine == null) { "Duplicate section '[$section]' at $where: it is already defined at line $firstLine." }
            } else if (!isOtherLanguage) {
                val entry = readEntry(statement, section, where)
                val duplicate = entries.firstOrNull { it.section == section && canonicalKey(it.key) == canonicalKey(entry.key) }
                require(duplicate == null) {
                    "Duplicate key '${entry.key}'${sectionLabel(section)} at $where: '${duplicate?.key}' is already set at line ${duplicate?.line}."
                }
                entries.add(entry)
            }
        }
        return entries
    }

    private fun readEntry(statement: TomlStatement, section: String?, where: String): Entry {
        require(statement.equalsIndex > 0) { "Invalid line at $where: '${statement.text}' (expected key = value)." }
        val keyText = statement.text.substring(0, statement.equalsIndex).trim()
        val key = TomlLexer.dottedKey(keyText, "the key at $where")?.singleOrNull() ?: keyText
        // Checked in inactive runner sections as well, so typos are caught early.
        if (key !in KNOWN_KEYS) {
            val suggestion = MutationCatalog.closestRuleSuggestion(key, KNOWN_KEYS)
            val hint = if (suggestion != null) " Did you mean '$suggestion'?" else ""
            throw IllegalArgumentException(
                "Unknown key '$key'${sectionLabel(section)} at $where (targeted-mutation-kotlin $TMT_VERSION).$hint",
            )
        }
        val value = statement.text.substring(statement.equalsIndex + 1).trim()
        require(value.isNotEmpty()) { "Missing value for '$key' at $where." }
        return Entry(section, key, value, statement.line)
    }

    private fun canonicalKey(key: String): String = KEY_ALIASES[key] ?: key

    private fun sectionLabel(section: String?): String = if (section != null) " in [$section]" else ""

    /** Returns the name of a known section, or of a section that belongs to another tool. */
    private fun readSectionHeader(header: String, where: String): String {
        val brackets = if (header.startsWith("[[")) 2 else 1
        val path = header.takeIf { it.endsWith("]".repeat(brackets)) }
            ?.let { TomlLexer.dottedKey(it.drop(brackets).dropLast(brackets), "the section at $where") }
            ?: throw IllegalArgumentException("Invalid section header at $where: '$header'.")
        val name = path.joinToString(".").lowercase()
        if (path.first().lowercase() in OTHER_LANGUAGE_SECTIONS) return name
        require(path.size == 1 && name in KNOWN_SECTIONS) {
            "Unknown section '[$name]' at $where (targeted-mutation-kotlin $TMT_VERSION). " +
                "Known sections: ${KNOWN_SECTIONS.sorted().joinToString(", ")}; " +
                "ignored sections of other TMT tools: ${OTHER_LANGUAGE_SECTIONS.sorted().joinToString(", ")}."
        }
        require(brackets == 1) { "Invalid section '[[$name]]' at $where: it is not an array of tables. Use [$name]." }
        return name
    }

    private fun applyEntry(cfg: ProjectConfig, entry: Entry, fileName: String): ProjectConfig {
        val key = entry.key
        val value = entry.value
        val where = "$fileName:${entry.line}"
        fun string() = parseString(key, value, where)
        fun strings() = parseStringArray(key, value, where)
        fun nonEmptyStrings() = strings().filter { it.isNotEmpty() }
        fun boolean() = parseBoolean(key, value, where)
        fun long(min: Long, max: Long) = parseInteger(key, value, min, max, where)
        fun int(min: Int) = parseInteger(key, value, min.toLong(), Int.MAX_VALUE.toLong(), where).toInt()
        return when (key) {
            "profile", "mutators" -> {
                val name = string()
                requireNotNull(MutationProfile.parse(name)) {
                    "Unknown $key '$name' in $where. Use ${MutationProfile.entries.joinToString(", ") { it.cliName }}."
                }
                cfg.copy(profile = name)
            }
            "module" -> cfg.copy(module = string())
            "android_variant", "variant" -> cfg.copy(androidVariant = string())
            "gradle_task" -> cfg.copy(gradleTask = string())
            "test", "test_filter" -> cfg.copy(testFilter = string())
            "timeout" -> cfg.copy(timeoutExplicit = true, timeoutSeconds = long(min = 1, max = MAX_TIMEOUT_SECONDS))
            "build_timeout" -> cfg.copy(buildTimeoutSeconds = long(min = 1, max = MAX_TIMEOUT_SECONDS))
            "kill_grace" -> cfg.copy(killGraceSeconds = long(min = 0, max = Long.MAX_VALUE))
            "infra_retries" -> cfg.copy(infraRetries = int(min = 0))
            "jobs" -> cfg.copy(jobs = int(min = 1))
            "devices" -> {
                val shared = if (entry.section == null) cfg.androidDevices else emptyList()
                cfg.copy(androidDevices = (shared + nonEmptyStrings()).distinct())
            }
            "android_clear_data" -> cfg.copy(androidClearData = boolean())
            "android_runner" -> cfg.copy(androidRunner = string().takeIf { it.isNotBlank() })
            "include" -> cfg.copy(includeGlobs = (cfg.includeGlobs + nonEmptyStrings()).distinct())
            "exclude" -> cfg.copy(excludeGlobs = (cfg.excludeGlobs + nonEmptyStrings()).distinct())
            "copy_exclude" -> cfg.copy(copyExcludes = (cfg.copyExcludes + nonEmptyStrings()).distinct())
            "checkpoint_files" -> cfg.copy(checkpointFiles = (cfg.checkpointFiles + strings()).distinct())
            "checkpoint_env" -> cfg.copy(checkpointEnv = (cfg.checkpointEnv + strings()).distinct())
            "exclude_rules" -> {
                val rules = nonEmptyStrings()
                MutationCatalog.validateRules(rules, "'$key' in $where", allowExcludeModifiers = true)
                cfg.copy(excludeRules = cfg.excludeRules + rules)
            }
            "jvm_args" -> cfg.copy(jvmArgs = cfg.jvmArgs + validateJvmArgs(strings(), "jvm_args in $where"))
            "fail_on_gaps" -> cfg.copy(failOnGaps = boolean())
            "fail_on_empty" -> cfg.copy(failOnEmpty = boolean())
            "require_reached" -> cfg.copy(requireReached = boolean())
            "fail_on_timeout" -> cfg.copy(failOnTimeout = boolean())
            "ignore_likely_equivalent" -> cfg.copy(ignoreLikelyEquivalent = boolean())
            "after_abnormal_exit" -> cfg.copy(afterAbnormalExit = string().takeIf { it.isNotBlank() })
            "after_failed_trial" -> cfg.copy(afterFailedTrial = string().takeIf { it.isNotBlank() })
            else -> error("Key '$key' is listed in KNOWN_KEYS but not handled")
        }
    }

    /**
     * Quoted strings must be closed and stand alone. Unquoted words are not valid TOML but keep working, because
     * earlier versions applied them as written.
     */
    private fun parseString(key: String, raw: String, where: String): String {
        if (raw.first() == '"' || raw.first() == '\'') {
            require(!raw.startsWith("\"\"\"") && !raw.startsWith("'''")) { "Multi-line strings are not supported for '$key' in $where." }
            val (value, end) = TomlLexer.readString(raw, 0, "'$key' in $where")
            require(end == raw.length) { "Invalid string for '$key' in $where: $raw" }
            return value
        }
        require(raw.first() != '[' && raw.first() != '{' && raw.none { it == '"' || it == '\'' }) {
            "Invalid string for '$key' in $where: $raw"
        }
        return raw
    }

    private fun parseInteger(key: String, raw: String, min: Long, max: Long, where: String): Long {
        val number = raw.takeIf { INTEGER.matches(it) }?.replace("_", "")?.toLongOrNull()
        return requireNotNull(number?.takeIf { it in min..max }) {
            "Invalid integer for '$key' in $where: $raw (expected an unquoted integer >= $min" +
                "${if (max < Int.MAX_VALUE) " and <= $max" else ""})"
        }
    }

    private fun parseBoolean(key: String, raw: String, where: String): Boolean = when (raw) {
        "true" -> true
        "false" -> false
        else -> throw IllegalArgumentException("Invalid boolean for '$key' in $where: '$raw' (expected true or false)")
    }

    private val DISALLOWED_JVM_LAUNCHER_FLAGS: Set<String> = setOf(
        "-jar", "-m", "--module", "-cp", "-classpath", "--class-path",
    )

    fun validateJvmArgs(args: List<String>, sourceLabel: String = "jvm_args"): List<String> {
        for (arg in args) {
            if (arg.isBlank()) {
                throw IllegalArgumentException("Invalid $sourceLabel entry: blank JVM argument is not allowed.")
            }
            if (arg.any { it == '\u0000' || it == '\n' || it == '\r' }) {
                throw IllegalArgumentException("Invalid $sourceLabel entry: JVM argument must not contain NUL or newline characters.")
            }
            if (!arg.startsWith("-")) {
                throw IllegalArgumentException(
                    "Invalid $sourceLabel entry: JVM option must start with '-' (bare class names and @argfiles are not allowed).",
                )
            }
            if (arg in DISALLOWED_JVM_LAUNCHER_FLAGS || arg.startsWith("--module=") || arg.startsWith("--class-path=")) {
                throw IllegalArgumentException(
                    "Invalid $sourceLabel entry: launcher target/classpath flags (-jar, -m, -cp, etc.) cannot be passed via JVM arguments.",
                )
            }
        }
        return args
    }

    private fun parseStringArray(key: String, raw: String, where: String): List<String> {
        require(raw.startsWith("[") && raw.endsWith("]")) { "Invalid array for '$key' in $where: expected [...] string array." }
        val inner = raw.substring(1, raw.length - 1).trim()
        val result = mutableListOf<String>()
        var i = 0
        fun skipWhitespace() {
            while (i < inner.length && inner[i].isWhitespace()) i++
        }
        while (i < inner.length) {
            require(inner[i] == '"' || inner[i] == '\'') { "Invalid element in '$key' in $where: expected quoted string at position $i." }
            val (value, end) = TomlLexer.readString(inner, i, "'$key' in $where")
            result.add(value)
            i = end
            skipWhitespace()
            if (i < inner.length) {
                require(inner[i] == ',') { "Expected ',' between elements in '$key' in $where." }
                i++
                skipWhitespace()
            }
        }
        return result
    }
}
