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
    val excludeRules: Set<String> = emptySet(),
    val failOnEmpty: Boolean? = null,
    val requireReached: Boolean? = null,
    val failOnTimeout: Boolean? = null,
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
        "include", "exclude", "copy_exclude", "exclude_rules",
        "fail_on_empty", "require_reached", "fail_on_timeout",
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
        val excludeRules = mutableSetOf<String>()
        var failOnEmpty: Boolean? = null
        var requireReached: Boolean? = null
        var failOnTimeout: Boolean? = null
        var afterAbnormalExit: String? = null
        var afterFailedTrial: String? = null
        val warnings = mutableListOf<String>()

        val activeSection = runnerSection?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
        var currentSection: String? = null
        var inUnknownSection = false

        for (rawLine in tomlText.lines()) {
            val line = stripComment(rawLine).trim()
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
            val value = line.substring(eqIdx + 1).trim()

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
                "exclude_rules" -> excludeRules.addAll(parseStringArray(value))
                "fail_on_empty" -> failOnEmpty = parseStrictBoolean(key, value)
                "require_reached" -> requireReached = parseStrictBoolean(key, value)
                "fail_on_timeout" -> failOnTimeout = parseStrictBoolean(key, value)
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
            excludeRules = excludeRules,
            failOnEmpty = failOnEmpty,
            requireReached = requireReached,
            failOnTimeout = failOnTimeout,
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

    private fun parseStringArray(v: String): List<String> {
        val trimmed = v.trim()
        if (!trimmed.startsWith("[") || !trimmed.endsWith("]")) return emptyList()
        val inner = trimmed.substring(1, trimmed.length - 1).trim()
        if (inner.isEmpty()) return emptyList()
        return inner.split(',').map { unquote(it) }.filter { it.isNotEmpty() }
    }
}
