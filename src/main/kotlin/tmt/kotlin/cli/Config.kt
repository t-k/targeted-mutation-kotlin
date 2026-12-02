package tmt.kotlin.cli

import tmt.kotlin.ast.MutationCatalog
import java.io.File

data class ProjectConfig(
    val profile: String? = null,
    val module: String? = null,
    val androidVariant: String? = null,
    val gradleTask: String? = null,
    val testFilter: String? = null,
    val timeoutSeconds: Long? = null,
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
    val failOnEmpty: Boolean? = null,
    val requireReached: Boolean? = null,
    val failOnTimeout: Boolean? = null,
    val ignoreLikelyEquivalent: Boolean? = null,
    val afterAbnormalExit: String? = null,
    val afterFailedTrial: String? = null,
    val warnings: List<String> = emptyList(),
)

/**
 * Minimal dependency-free parser for `.tmt.toml` project configuration files.
 *
 * Supports shared top-level settings and optional runner-scoped sections (`[jvm]` and `[android_e2e]`)
 * so projects can keep common exclusions alongside runner-specific timeouts, tasks, and cleanup hooks.
 */
object ConfigLoader {
    private val KNOWN_SECTIONS: Set<String> = setOf("jvm", "android_e2e")

    private val KNOWN_KEYS: Set<String> = setOf(
        "profile", "mutators", "module", "android_variant", "variant", "gradle_task",
        "test", "test_filter", "timeout", "build_timeout", "kill_grace", "infra_retries",
        "jobs", "devices", "android_clear_data", "android_runner",
        "include", "exclude", "copy_exclude", "checkpoint_files", "checkpoint_env", "exclude_rules", "jvm_args",
        "fail_on_empty", "require_reached", "fail_on_timeout", "ignore_likely_equivalent",
        "after_abnormal_exit", "after_failed_trial",
    )

    fun load(rootDir: File, runnerSection: String? = null): ProjectConfig {
        val file = File(rootDir, ".tmt.toml")
        if (!file.isFile) return ProjectConfig()
        return parse(file.readText(), runnerSection = runnerSection)
    }

    fun parse(tomlText: String, runnerSection: String? = null): ProjectConfig {
        var profile: String? = null
        var module: String? = null
        var androidVariant: String? = null
        var gradleTask: String? = null
        var testFilter: String? = null
        var timeoutSeconds: Long? = null
        var buildTimeoutSeconds: Long? = null
        var killGraceSeconds: Long? = null
        var infraRetries: Int? = null
        var jobs: Int? = null
        val androidDevices = mutableListOf<String>()
        var androidClearData: Boolean? = null
        var androidRunner: String? = null
        val includeGlobs = mutableListOf<String>()
        val excludeGlobs = mutableListOf<String>()
        val copyExcludes = mutableListOf<String>()
        val checkpointFiles = mutableListOf<String>()
        val checkpointEnv = mutableListOf<String>()
        val excludeRules = mutableSetOf<String>()
        val jvmArgs = mutableListOf<String>()
        var failOnEmpty: Boolean? = null
        var requireReached: Boolean? = null
        var failOnTimeout: Boolean? = null
        var ignoreLikelyEquivalent: Boolean? = null
        var afterAbnormalExit: String? = null
        var afterFailedTrial: String? = null
        val warnings = mutableListOf<String>()

        val activeSection = runnerSection?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
        var currentSection: String? = null
        var inUnknownSection = false

        val rawLines = tomlText.lines()
        var lineIdx = 0
        while (lineIdx < rawLines.size) {
            var line = stripComment(rawLines[lineIdx]).trim()
            lineIdx++
            if (line.isEmpty()) continue
            if (line.startsWith("[") && line.endsWith("]")) {
                val secName = line.substring(1, line.length - 1).trim().lowercase()
                currentSection = secName
                if (secName !in KNOWN_SECTIONS) {
                    inUnknownSection = true
                    warnings.add(
                        "Unknown section '[$secName]' in .tmt.toml (ignored by targeted-mutation-kotlin $TMT_VERSION). Known sections: ${KNOWN_SECTIONS.sorted().joinToString(", ")}.",
                    )
                } else {
                    inUnknownSection = false
                }
                continue
            }
            if (inUnknownSection) continue

            val eqIdx = line.indexOf('=')
            if (eqIdx <= 0) continue
            val key = line.substring(0, eqIdx).trim()
            var value = line.substring(eqIdx + 1).trim()
            // Support multi-line TOML arrays (`key = [\n ... \n]`) while preserving physical newlines
            // so unclosed single-line strings spanning physical lines are still rejected strictly.
            if (value.startsWith("[") && !hasClosingBracketOutsideQuotes(value)) {
                val sb = StringBuilder(value)
                while (lineIdx < rawLines.size && !hasClosingBracketOutsideQuotes(sb.toString())) {
                    val nextClean = stripComment(rawLines[lineIdx]).trim()
                    lineIdx++
                    if (nextClean.isNotEmpty()) {
                        sb.append('\n').append(nextClean)
                    }
                }
                value = sb.toString().trim()
            }

            // Validate unknown keys even inside inactive known sections so typos are caught early
            if (key !in KNOWN_KEYS) {
                val suggestion = MutationCatalog.closestRuleSuggestion(key, KNOWN_KEYS)
                val hint = if (suggestion != null) " Did you mean '$suggestion'?" else ""
                val secLabel = if (currentSection != null) " in [$currentSection]" else ""
                warnings.add(
                    "Unknown key '$key'$secLabel in .tmt.toml (ignored by targeted-mutation-kotlin $TMT_VERSION).$hint",
                )
                continue
            }

            // Apply top-level keys always; apply section keys only when they match activeSection
            val applies = currentSection == null || (activeSection != null && currentSection == activeSection)
            if (!applies) continue

            when (key) {
                "profile", "mutators" -> profile = unquote(value)
                "module" -> module = unquote(value)
                "android_variant", "variant" -> androidVariant = unquote(value)
                "gradle_task" -> gradleTask = unquote(value)
                "test", "test_filter" -> testFilter = unquote(value)
                "timeout" -> timeoutSeconds = value.toLongOrNull()
                "build_timeout" -> buildTimeoutSeconds = value.toLongOrNull()
                "kill_grace" -> killGraceSeconds = value.toLongOrNull()
                "infra_retries" -> infraRetries = value.toIntOrNull()
                "jobs" -> jobs = value.toIntOrNull()?.takeIf { it >= 1 }
                "devices" -> {
                    if (currentSection != null) androidDevices.clear()
                    androidDevices.addAll(parseStringArray(value))
                }
                "android_clear_data" -> androidClearData = parseStrictBoolean(key, value)
                "android_runner" -> androidRunner = unquote(value).takeIf { it.isNotBlank() }
                "include" -> includeGlobs.addAll(parseStringArray(value))
                "exclude" -> excludeGlobs.addAll(parseStringArray(value))
                "copy_exclude" -> copyExcludes.addAll(parseStringArray(value))
                "checkpoint_files" -> checkpointFiles.addAll(parseStrictStringArray(key, value))
                "checkpoint_env" -> checkpointEnv.addAll(parseStrictStringArray(key, value))
                "exclude_rules" -> excludeRules.addAll(parseStringArray(value))
                "jvm_args" -> jvmArgs.addAll(validateJvmArgs(parseStrictStringArray(key, value), "jvm_args in .tmt.toml"))
                "fail_on_empty" -> failOnEmpty = parseStrictBoolean(key, value)
                "require_reached" -> requireReached = parseStrictBoolean(key, value)
                "fail_on_timeout" -> failOnTimeout = parseStrictBoolean(key, value)
                "ignore_likely_equivalent" -> ignoreLikelyEquivalent = parseStrictBoolean(key, value)
                "after_abnormal_exit" -> afterAbnormalExit = unquote(value).takeIf { it.isNotBlank() }
                "after_failed_trial" -> afterFailedTrial = unquote(value).takeIf { it.isNotBlank() }
            }
        }

        return ProjectConfig(
            profile = profile,
            module = module,
            androidVariant = androidVariant,
            gradleTask = gradleTask,
            testFilter = testFilter,
            timeoutSeconds = timeoutSeconds,
            buildTimeoutSeconds = buildTimeoutSeconds,
            killGraceSeconds = killGraceSeconds,
            infraRetries = infraRetries,
            jobs = jobs,
            androidDevices = androidDevices.distinct(),
            androidClearData = androidClearData,
            androidRunner = androidRunner,
            includeGlobs = includeGlobs.distinct(),
            excludeGlobs = excludeGlobs.distinct(),
            copyExcludes = copyExcludes.distinct(),
            checkpointFiles = checkpointFiles.distinct(),
            checkpointEnv = checkpointEnv.distinct(),
            excludeRules = excludeRules,
            jvmArgs = jvmArgs.toList(),
            failOnEmpty = failOnEmpty,
            requireReached = requireReached,
            failOnTimeout = failOnTimeout,
            ignoreLikelyEquivalent = ignoreLikelyEquivalent,
            afterAbnormalExit = afterAbnormalExit,
            afterFailedTrial = afterFailedTrial,
            warnings = warnings,
        )
    }

    private fun stripComment(line: String): String {
        var inDoubleQuotes = false
        var inSingleQuotes = false
        var escaped = false
        for (i in line.indices) {
            val c = line[i]
            if (escaped) {
                escaped = false
                continue
            }
            when (c) {
                '\\' -> if (inDoubleQuotes) escaped = true
                '"' -> if (!inSingleQuotes) inDoubleQuotes = !inDoubleQuotes
                '\'' -> if (!inDoubleQuotes) inSingleQuotes = !inSingleQuotes
                '#' -> if (!inDoubleQuotes && !inSingleQuotes) return line.substring(0, i)
            }
        }
        return line
    }

    private fun unquote(v: String): String =
        v.trim().removePrefix("\"").removeSuffix("\"").removePrefix("'").removeSuffix("'")

    private fun parseStrictBoolean(key: String, raw: String): Boolean {
        val trimmed = raw.trim()
        return when (trimmed) {
            "true" -> true
            "false" -> false
            else -> throw IllegalArgumentException("Invalid boolean for '$key' in .tmt.toml: '$trimmed' (expected true or false)")
        }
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

    private fun hasClosingBracketOutsideQuotes(s: String): Boolean {
        var inDouble = false
        var inSingle = false
        var escaped = false
        for (c in s) {
            if (escaped) {
                escaped = false
                continue
            }
            when (c) {
                '\\' -> if (inDouble) escaped = true
                '"' -> if (!inSingle) inDouble = !inDouble
                '\'' -> if (!inDouble) inSingle = !inSingle
                ']' -> if (!inDouble && !inSingle) return true
            }
        }
        return false
    }

    private fun parseStrictStringArray(key: String, raw: String): List<String> {
        val trimmed = raw.trim()
        if (!trimmed.startsWith("[") || !trimmed.endsWith("]")) {
            throw IllegalArgumentException("Invalid array for '$key' in .tmt.toml: expected [...] string array.")
        }
        val inner = trimmed.substring(1, trimmed.length - 1).trim()
        if (inner.isEmpty()) return emptyList()

        val result = mutableListOf<String>()
        var i = 0
        while (i < inner.length) {
            while (i < inner.length && inner[i].isWhitespace()) i++
            if (i >= inner.length) break
            val quote = inner[i]
            if (quote != '"' && quote != '\'') {
                throw IllegalArgumentException(
                    "Invalid element in '$key' in .tmt.toml: expected quoted string at position $i.",
                )
            }
            i++
            val sb = StringBuilder()
            var closed = false
            while (i < inner.length) {
                val c = inner[i]
                i++
                if (c == '\n' || c == '\r') {
                    throw IllegalArgumentException("Unterminated string across newline in '$key' in .tmt.toml.")
                }
                if (quote == '"' && c == '\\') {
                    if (i >= inner.length) {
                        throw IllegalArgumentException("Unterminated escape sequence in '$key' in .tmt.toml.")
                    }
                    val esc = inner[i]
                    i++
                    when (esc) {
                        '"' -> sb.append('"')
                        '\\' -> sb.append('\\')
                        'n' -> sb.append('\n')
                        'r' -> sb.append('\r')
                        't' -> sb.append('\t')
                        else -> throw IllegalArgumentException("Unsupported escape '\\$esc' in '$key' in .tmt.toml.")
                    }
                } else if (c == quote) {
                    closed = true
                    break
                } else {
                    sb.append(c)
                }
            }
            if (!closed) {
                throw IllegalArgumentException("Unterminated string in '$key' in .tmt.toml.")
            }
            result.add(sb.toString())
            while (i < inner.length && inner[i].isWhitespace()) i++
            if (i < inner.length) {
                if (inner[i] != ',') {
                    throw IllegalArgumentException("Expected ',' between elements in '$key' in .tmt.toml.")
                }
                i++
            }
        }
        return result
    }

    private fun parseStringArray(v: String): List<String> {
        val trimmed = v.trim()
        if (!trimmed.startsWith("[") || !trimmed.endsWith("]")) return emptyList()
        val inner = trimmed.substring(1, trimmed.length - 1).trim()
        if (inner.isEmpty()) return emptyList()
        return inner.split(',').map { unquote(it) }.filter { it.isNotEmpty() }
    }
}
