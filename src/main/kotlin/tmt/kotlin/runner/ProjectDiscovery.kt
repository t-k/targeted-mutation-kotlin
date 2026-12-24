package tmt.kotlin.runner

import java.io.File
import java.nio.file.FileSystems
import java.nio.file.Path

enum class ProjectKind {
    JVM_GRADLE,
    ANDROID_GRADLE,
    KMP_GRADLE,
}

data class DiscoveredProject(
    val rootDir: File,
    val kind: ProjectKind,
    val gradleExecutable: String,
    val defaultTestTask: String,
    val modulePath: String?,
    val mainSourceRoot: File,
    val kotlinSourceFiles: List<File>,
    val testSourceFiles: List<File>,
    val projectName: String = rootDir.name,
    val javaSourceFileCount: Int = 0,
    /** True for a root run over plain JVM and KMP modules: neither `test` nor `jvmTest` runs the tests of both. */
    val hasMixedJvmAndKmpModules: Boolean = false,
    /** Lists the modules of a mixed build for diagnostics, e.g. `JVM: :server; KMP: :shared`. */
    val mixedModuleSummary: String? = null,
)

/**
 * Discovers JVM, Android, and Kotlin Multiplatform Gradle projects and their Kotlin source files.
 */
object ProjectDiscovery {
    private val ALWAYS_EXCLUDED_DIRS = setOf(
        ".git", ".gradle", ".idea", ".kotlin", ".worktree", ".superpowers", ".claude",
        "node_modules",
    )

    private val ROOT_ONLY_EXCLUDED_DIRS = setOf(
        "docs.local", "states",
    )

    private val MODULE_OUTPUT_DIRS = setOf(
        "build", "out",
    )

    internal fun discoverModuleDirPaths(canonicalRoot: File): Set<Path> =
        discoverModuleDirs(canonicalRoot)
            .map { it.toPath().toAbsolutePath().normalize() }
            .toSet()

    /**
     * Returns true when [dir] is a build output or tool-state directory that should be skipped
     * during source discovery, workspace snapshotting, and checkpoint fingerprinting.
     *
     * Unlike blanket name matching, `build` and `out` are only excluded at the project root or
     * directly under a Gradle module/buildSrc directory (including modules declared in
     * `settings.gradle(.kts)` without their own `build.gradle(.kts)`), and `docs.local` / `states`
     * only at the project root, so legitimate Kotlin packages like `src/main/kotlin/build/` or
     * `src/main/kotlin/states/` and fixtures like `fixtures/build/` are never silently dropped.
     */
    internal fun isOmittedDirectory(
        dir: File,
        canonicalRoot: File,
        moduleDirPaths: Set<Path>? = null,
    ): Boolean {
        val name = dir.name
        if (name in ALWAYS_EXCLUDED_DIRS) return true
        val rootPath = canonicalRoot.toPath().toAbsolutePath().normalize()
        val parentFile = dir.parentFile ?: return false
        val parentPath = parentFile.toPath().toAbsolutePath().normalize()
        if (name in ROOT_ONLY_EXCLUDED_DIRS) {
            return parentPath == rootPath
        }
        if (name in MODULE_OUTPUT_DIRS) {
            if (parentPath == rootPath) return true
            if (hasGradleProjectMarker(parentFile)) return true
            val includedModules = moduleDirPaths ?: discoverModuleDirPaths(canonicalRoot)
            if (parentPath in includedModules) return true
            if ((parentFile.name == "buildSrc" || parentFile.name == "build-logic") &&
                parentFile.parentFile?.toPath()?.toAbsolutePath()?.normalize() == rootPath
            ) {
                return true
            }
            return false
        }
        return false
    }

    private val MAIN_SOURCE_REL_DIRS = listOf(
        "src/main/kotlin",
        "src/main/java",
        "src/commonMain/kotlin",
        "src/jvmMain/kotlin",
        "src/androidMain/kotlin",
    )

    private val PLAIN_JVM_SOURCE_REL_DIRS = listOf("src/main/kotlin", "src/main/java", "src/test/kotlin", "src/test/java")

    private val TEST_SOURCE_REL_DIRS = listOf(
        "src/test/kotlin",
        "src/test/java",
        "src/commonTest/kotlin",
        "src/jvmTest/kotlin",
        "src/androidUnitTest/kotlin",
    )

    internal fun hasGradleProjectMarker(dir: File): Boolean =
        dir.isDirectory && listOf("build.gradle.kts", "build.gradle", "settings.gradle.kts", "settings.gradle")
            .any { File(dir, it).isFile }

    internal fun hasOwnSettingsFile(dir: File): Boolean =
        dir.isDirectory && listOf("settings.gradle.kts", "settings.gradle")
            .any { File(dir, it).isFile }

    internal fun isIncludedModuleDir(root: File, candidateDir: File): Boolean {
        val canonicalRoot = root.canonicalFile
        val canonicalCand = candidateDir.canonicalFile
        if (canonicalCand == canonicalRoot) return false
        return discoverModuleDirs(canonicalRoot).any { it.canonicalFile == canonicalCand }
    }

    fun discover(
        rootDir: File,
        modulePath: String? = null,
        androidVariant: String = "debug",
        explicitGradleTask: String? = null,
        explicitPaths: List<String> = emptyList(),
        includeGlobs: List<String> = emptyList(),
        excludeGlobs: List<String> = emptyList(),
        requireEachIncludeMatch: Boolean = false,
    ): DiscoveredProject {
        val canonicalRoot = rootDir.canonicalFile
        require(canonicalRoot.isDirectory) { "Project root does not exist or is not a directory: $rootDir" }

        val hasRootGradleFile = hasGradleProjectMarker(canonicalRoot)
        if (!hasRootGradleFile) {
            val ancestorProject = findAncestorGradleProject(canonicalRoot)
            if (ancestorProject != null) {
                val relSub = ancestorProject.toPath().relativize(canonicalRoot.toPath()).toString().replace('\\', '/')
                throw IllegalArgumentException(
                    "No Gradle build file found in '$rootDir'. It looks like a subdirectory of Gradle project '${ancestorProject.path}'; " +
                        "pass --root \"${ancestorProject.path}\" \"$relSub\" (or run from project root with positional path \"$relSub\") instead.",
                )
            }
        }

        val moduleDir = resolveModuleDir(canonicalRoot, modulePath)
        val buildFile = buildScriptOf(moduleDir) ?: buildScriptOf(canonicalRoot)
        val moduleDirs = if (modulePath == null) discoverModuleDirs(canonicalRoot) else listOf(moduleDir)
        val buildScriptText = if (modulePath == null) {
            moduleDirs.mapNotNull { buildScriptOf(it) }.joinToString("\n") { it.readText() }
        } else {
            buildFile?.readText().orEmpty()
        }
        // Only a root run, or a module that refers to Android itself, looks for AGP in the shared Version Catalog:
        // a pure JVM module must not become Android just because `:app` declares AGP there.
        val inspectsCatalogForAndroid = modulePath == null ||
            buildScriptText.contains("libs.plugins.android") ||
            buildScriptText.contains("android {")
        val androidCatalogText = File(canonicalRoot, "gradle/libs.versions.toml")
            .takeIf { inspectsCatalogForAndroid && it.isFile }?.readText().orEmpty()

        val catalogs = readPluginCatalogs(canonicalRoot)
        val kmpPluginAliases = catalogs.values.flatMapTo(LinkedHashSet()) { kmpAliasesOf(it) }
        val kmpModules = moduleDirs.filter { dir ->
            dir.hasCommonMain() || appliesKmpPlugin(buildScriptOf(dir)?.readText().orEmpty(), kmpPluginAliases, catalogs)
        }
        val plainJvmModules = moduleDirs.filter { it.hasPlainJvmSources() && it !in kmpModules }
        // `src/main` and `src/test` of an Android module belong to the variant test tasks, so they do not make a build mixed.
        val jvmOnlyModules = plainJvmModules.filterNot { dir ->
            appliesAndroidPlugin(activeBuildScriptLines(buildScriptOf(dir)?.readText().orEmpty()).joinToString("\n"))
        }
        val isMixedBuild = modulePath == null && jvmOnlyModules.isNotEmpty() && kmpModules.isNotEmpty()
        val kind = detectProjectKind(
            buildScriptText = buildScriptText,
            kmpPluginAliases = kmpPluginAliases,
            hasCommonMain = moduleDirs.any { it.hasCommonMain() },
            pluginCatalogs = catalogs,
            androidCatalogText = androidCatalogText,
            hasPlainJvmModule = modulePath == null && plainJvmModules.isNotEmpty(),
        )

        val gradlePrefix = gradleTaskPrefix(modulePath)
        // `--module :` selects the root project only, but an unqualified task name also runs in every subproject.
        val explicitTask = explicitGradleTask?.let { if (gradlePrefix == ":" && ':' !in it) ":$it" else it }
        val defaultTaskName = explicitTask ?: when (kind) {
            ProjectKind.ANDROID_GRADLE -> {
                val capVariant = androidVariant.replaceFirstChar { it.uppercaseChar() }
                "${gradlePrefix}test${capVariant}UnitTest"
            }
            ProjectKind.KMP_GRADLE -> "${gradlePrefix}jvmTest"
            ProjectKind.JVM_GRADLE -> "${gradlePrefix}test"
        }

        val gradlew = File(canonicalRoot, if (isWindows()) "gradlew.bat" else "gradlew")
        val gradleExec = if (gradlew.isFile) gradlew.absolutePath else "gradle"

        val mainSourceRoot = MAIN_SOURCE_REL_DIRS
            .map { File(moduleDir, it) }
            .firstOrNull { it.isDirectory }
            ?: File(moduleDir, "src/main/kotlin")

        val resolvedExplicitTargets = explicitPaths.map { p ->
            val raw = File(p)
            val target = if (raw.isAbsolute) raw else File(canonicalRoot, p)
            if (!target.exists()) {
                throw IllegalArgumentException("Specified path does not exist: $p")
            }
            val canonicalTarget = target.canonicalFile
            if (!canonicalTarget.toPath().startsWith(canonicalRoot.toPath())) {
                if (canonicalTarget.isDirectory && hasGradleProjectMarker(canonicalTarget)) {
                    throw IllegalArgumentException(
                        "Specified path '$p' is outside project root '${canonicalRoot.path}'. Did you mean --root \"$p\"?",
                    )
                }
                throw IllegalArgumentException(
                    "Specified path '$p' exists outside project root '${canonicalRoot.path}'. Pass --root pointing to its Gradle project root.",
                )
            }
            canonicalTarget
        }

        val rawSources = if (resolvedExplicitTargets.isNotEmpty()) {
            resolvedExplicitTargets.flatMap { target ->
                if (target.isFile) {
                    if (target.extension == "kt") listOf(target) else emptyList()
                } else {
                    walkKotlinFiles(target, canonicalRoot)
                }
            }
        } else {
            moduleDirs.flatMap { mod ->
                MAIN_SOURCE_REL_DIRS.flatMap { rel ->
                    val dir = File(mod, rel)
                    if (dir.isDirectory && dir.canonicalFile.toPath().startsWith(canonicalRoot.toPath())) {
                        walkKotlinFiles(dir, canonicalRoot)
                    } else {
                        emptyList()
                    }
                }
            }
        }

        val rawTests = moduleDirs
            .flatMap { mod ->
                TEST_SOURCE_REL_DIRS.flatMap { rel ->
                    val dir = File(mod, rel)
                    if (dir.isDirectory && dir.canonicalFile.toPath().startsWith(canonicalRoot.toPath())) {
                        walkTestFiles(dir, canonicalRoot)
                    } else {
                        emptyList()
                    }
                }
            }

        val canonicalRawSources = rawSources.map { it.canonicalFile }.distinct()
        val afterInclude = if (includeGlobs.isEmpty()) {
            canonicalRawSources
        } else {
            canonicalRawSources.filter { file ->
                val rel = canonicalRoot.toPath().relativize(file.toPath()).toString().replace('\\', '/')
                includeGlobs.any { matchesPathFilter(rel, it, canonicalRoot) }
            }
        }
        if (includeGlobs.isNotEmpty()) {
            val unmatchedGlobs = if (requireEachIncludeMatch) {
                includeGlobs.filter { glob ->
                    canonicalRawSources.none { file ->
                        val rel = canonicalRoot.toPath().relativize(file.toPath()).toString().replace('\\', '/')
                        matchesPathFilter(rel, glob, canonicalRoot)
                    }
                }
            } else if (afterInclude.isEmpty()) {
                includeGlobs
            } else {
                emptyList()
            }
            if (unmatchedGlobs.isNotEmpty()) {
                val matchedJavaCount = countJavaFilesInScope(
                    canonicalRoot = canonicalRoot,
                    modulePath = modulePath,
                    moduleDir = moduleDir,
                    resolvedExplicitTargets = resolvedExplicitTargets,
                    includeGlobs = unmatchedGlobs,
                    excludeGlobs = excludeGlobs,
                )
                val javaHint = if (matchedJavaCount > 0) {
                    " (matched $matchedJavaCount .java file(s); Java sources are not mutated)"
                } else {
                    ""
                }
                throw IllegalArgumentException(
                    "No Kotlin source files matched --include pattern(s): ${unmatchedGlobs.joinToString(", ")}$javaHint",
                )
            }
        }
        val filteredSources = afterInclude
            .filter { file ->
                val rel = canonicalRoot.toPath().relativize(file.toPath()).toString().replace('\\', '/')
                excludeGlobs.none { matchesPathFilter(rel, it, canonicalRoot) }
            }
            .sortedBy { it.path }

        val javaSourceFileCount = if (filteredSources.isEmpty()) {
            countJavaFilesInScope(
                canonicalRoot = canonicalRoot,
                modulePath = modulePath,
                moduleDir = moduleDir,
                resolvedExplicitTargets = resolvedExplicitTargets,
                includeGlobs = includeGlobs,
                excludeGlobs = excludeGlobs,
            )
        } else {
            0
        }

        return DiscoveredProject(
            rootDir = canonicalRoot,
            kind = kind,
            gradleExecutable = gradleExec,
            defaultTestTask = defaultTaskName,
            modulePath = modulePath,
            mainSourceRoot = mainSourceRoot,
            kotlinSourceFiles = filteredSources,
            testSourceFiles = rawTests.map { it.canonicalFile }.distinct().sortedBy { it.path },
            projectName = resolveProjectName(canonicalRoot),
            javaSourceFileCount = javaSourceFileCount,
            hasMixedJvmAndKmpModules = isMixedBuild,
            mixedModuleSummary = if (isMixedBuild) {
                "JVM: ${summarizeModules(canonicalRoot, jvmOnlyModules)}; KMP: ${summarizeModules(canonicalRoot, kmpModules)}"
            } else {
                null
            },
        )
    }

    private fun summarizeModules(root: File, modules: List<File>): String {
        val names = modules.map { dir ->
            val rel = root.toPath().relativize(dir.canonicalFile.toPath()).toString().replace('\\', '/')
            if (rel.isEmpty()) "root project" else ":" + rel.replace('/', ':')
        }
        val omitted = names.size - MAX_SUMMARIZED_MODULES
        return names.take(MAX_SUMMARIZED_MODULES).joinToString(", ") + if (omitted > 0) " (+$omitted more)" else ""
    }

    private fun resolveProjectName(root: File): String {
        val settingsFile = listOf("settings.gradle.kts", "settings.gradle")
            .map { File(root, it) }
            .firstOrNull { it.isFile }
        if (settingsFile != null) {
            val match = Regex("""rootProject\.name\s*=\s*["']([^"']+)["']""").find(settingsFile.readText())
            if (match != null && match.groupValues[1].isNotBlank()) {
                return match.groupValues[1].trim()
            }
        }
        return root.name
    }

    /**
     * Android wins over KMP because a KMP module with an Android target runs its unit tests through the Android
     * plugin's tasks. [hasCommonMain] covers convention plugins (`buildSrc` / `build-logic`), where the module's own
     * build script never names the multiplatform plugin. [hasPlainJvmModule] marks a root run with JVM modules, whose
     * default task is `test`. Campaigns reject a mixed build ([DiscoveredProject.hasMixedJvmAndKmpModules]) before that
     * task could silently skip the KMP modules.
     *
     * [pluginCatalogs] maps a catalog name to its plugin IDs by alias. [kmpPluginAliases] only decides for catalogs
     * that are missing there.
     */
    internal fun detectProjectKind(
        buildScriptText: String,
        kmpPluginAliases: Set<String> = emptySet(),
        hasCommonMain: Boolean = false,
        pluginCatalogs: Map<String, Map<String, String>> = emptyMap(),
        androidCatalogText: String = "",
        hasPlainJvmModule: Boolean = false,
    ): ProjectKind = when {
        listOf(buildScriptText, androidCatalogText).any { appliesAndroidPlugin(it) } -> ProjectKind.ANDROID_GRADLE
        hasPlainJvmModule -> ProjectKind.JVM_GRADLE
        hasCommonMain || appliesKmpPlugin(buildScriptText, kmpPluginAliases, pluginCatalogs) -> ProjectKind.KMP_GRADLE
        else -> ProjectKind.JVM_GRADLE
    }

    private fun appliesAndroidPlugin(text: String): Boolean =
        text.contains("com.android.application") ||
            text.contains("com.android.library") ||
            text.contains("com.android.dynamic-feature") ||
            text.contains("libs.plugins.android.") ||
            Regex("""\bandroid\s*\{""").containsMatchIn(text)

    private const val MAX_SUMMARIZED_MODULES = 5
    private const val KMP_PLUGIN_ID = "org.jetbrains.kotlin.multiplatform"
    private const val DEFAULT_KMP_PLUGIN_ALIAS = "kotlin.multiplatform"
    private const val DEFAULT_CATALOG_NAME = "libs"
    private const val CATALOG_FILE_SUFFIX = ".versions.toml"
    private val PLUGIN_NOT_APPLIED = Regex("""\bapply\s*\(?\s*false\b""")
    private val PLUGIN_ACCESSOR = Regex("""\b(\w+)\.plugins\.(\w+(?:\.\w+)*)""")
    private val ACCESSOR_CALL_SUFFIX = Regex("""\.(?:get|asProvider)(?:\..*)?$""")

    // Only at the start of a line: globs such as `"**/build/**"` also contain `/*` and `*/`.
    private val BLOCK_COMMENT = Regex("""(?m)^[ \t]*/\*[\s\S]*?\*/""")
    private val TOML_TABLE_HEADER = Regex("""^\s*\[([^\[\]]+)]\s*(?:#.*)?$""")
    private val TOML_KEY_VALUE = Regex("""^\s*["']?([A-Za-z0-9_.\-]+)["']?\s*=\s*(.+)$""")
    private val TOML_INLINE_ID = Regex("""\bid\s*=\s*["']([^"']+)["']""")
    private val TOML_STRING = Regex("""^\s*["']([^"']+)["']""")

    // `create("tools") { from(files("gradle/tools.versions.toml")) }`, or `tools { from(files(...)) }` in Groovy.
    private val CATALOG_DECLARATION = Regex(
        """(?:\bcreate\s*\(\s*["'](\w+)["']\s*\)|\b(\w+))\s*\{\s*from\s*\(?\s*(?:\w+\.)*files\s*\(\s*["']([^"']+)["']""",
    )

    /** Lines of a build script without comments and `apply false` declarations. */
    private fun activeBuildScriptLines(buildScriptText: String): List<String> =
        buildScriptText.replace(BLOCK_COMMENT, "").lines()
            .map { it.substringBefore("//") }
            .filterNot { PLUGIN_NOT_APPLIED.containsMatchIn(it) }

    /** True when a build script applies the KMP plugin, ignoring comments and `apply false` declarations. */
    private fun appliesKmpPlugin(
        buildScriptText: String,
        kmpPluginAliases: Set<String>,
        pluginCatalogs: Map<String, Map<String, String>>,
    ): Boolean = activeBuildScriptLines(buildScriptText)
        .any { line ->
            line.contains("kotlin(\"multiplatform\")") ||
                line.contains(KMP_PLUGIN_ID) ||
                PLUGIN_ACCESSOR.findAll(line).any { match ->
                    val (catalogName, accessor) = match.destructured
                    val alias = accessor.replace(ACCESSOR_CALL_SUFFIX, "")
                    val catalog = pluginCatalogs[catalogName]
                    val pluginId = catalog?.get(alias)
                    when {
                        pluginId != null -> pluginId == KMP_PLUGIN_ID
                        // The alias may be added in the settings script, so only its conventional name is a hint.
                        catalog != null -> alias == DEFAULT_KMP_PLUGIN_ALIAS
                        else -> alias == DEFAULT_KMP_PLUGIN_ALIAS || alias in kmpPluginAliases
                    }
                }
        }

    /**
     * Returns the aliases mapped to the Kotlin Multiplatform plugin in `[plugins]`, in type-safe accessor form
     * (`kotlin-multiplatform` and `kotlin_multiplatform` both become `kotlin.multiplatform`).
     */
    internal fun parseKmpPluginAliases(versionCatalogText: String): Set<String> =
        kmpAliasesOf(parsePluginIds(versionCatalogText))

    private fun kmpAliasesOf(pluginIds: Map<String, String>): Set<String> =
        pluginIds.filterValues { it == KMP_PLUGIN_ID }.keys

    /** Returns the plugin ID of every alias in `[plugins]`, keyed by its type-safe accessor form. */
    internal fun parsePluginIds(versionCatalogText: String): Map<String, String> {
        val pluginIds = LinkedHashMap<String, String>()
        var table = ""
        for (line in versionCatalogText.lines()) {
            val header = TOML_TABLE_HEADER.find(line)
            if (header != null) {
                table = header.groupValues[1].trim()
                continue
            }
            val isAliasTable = table.startsWith("plugins.")
            if (table != "plugins" && !isAliasTable) continue
            val (key, rawValue) = TOML_KEY_VALUE.find(line)?.destructured ?: continue
            val value = rawValue.substringBefore('#')
            // `[plugins.kmp]` + `id = "..."` and `kmp.id = "..."` are the long forms of `kmp = { id = "..." }`.
            val path = if (isAliasTable) "${table.removePrefix("plugins.").trim('"', '\'')}.$key" else key
            val text = TOML_STRING.find(value)?.groupValues?.get(1)
            val (alias, pluginId) = when {
                path.endsWith(".id") -> path.removeSuffix(".id") to text
                '.' in path -> continue
                text != null -> path to text.substringBefore(':')
                else -> path to TOML_INLINE_ID.find(value)?.groupValues?.get(1)
            }
            if (pluginId != null) pluginIds[alias.replace('-', '.').replace('_', '.')] = pluginId
        }
        return pluginIds
    }

    /**
     * Reads the plugin IDs of every version catalog by catalog name. The settings script may import a file under
     * another name; every remaining `gradle/<name>.versions.toml` is assumed to be the catalog `<name>`.
     */
    private fun readPluginCatalogs(root: File): Map<String, Map<String, String>> {
        val files = LinkedHashMap<String, File>()
        val settings = listOf("settings.gradle.kts", "settings.gradle").map { File(root, it) }.firstOrNull { it.isFile }
        val settingsText = settings?.readText().orEmpty()
            .replace(BLOCK_COMMENT, "").lines().joinToString("\n") { it.substringBefore("//") }
        for (match in CATALOG_DECLARATION.findAll(settingsText)) {
            val name = match.groupValues[1].ifEmpty { match.groupValues[2] }
            val path = match.groupValues[3].removePrefix("\$rootDir/").removePrefix("\${rootDir}/")
            files[name] = if (File(path).isAbsolute) File(path) else File(root, path)
        }
        val declaredFiles = files.values.map { it.canonicalFile }.toSet()
        for (file in File(root, "gradle").listFiles().orEmpty().filter { it.name.endsWith(CATALOG_FILE_SUFFIX) }.sorted()) {
            val name = file.name.removeSuffix(CATALOG_FILE_SUFFIX)
            // Gradle imports `libs.versions.toml` as `libs` on its own, even when the file is also used elsewhere.
            if (name == DEFAULT_CATALOG_NAME || file.canonicalFile !in declaredFiles) files.putIfAbsent(name, file)
        }
        return files.filterValues { it.isFile }.mapValues { (_, file) -> parsePluginIds(file.readText()) }
    }

    private fun buildScriptOf(dir: File): File? =
        listOf("build.gradle.kts", "build.gradle").map { File(dir, it) }.firstOrNull { it.isFile }

    private fun File.hasCommonMain(): Boolean = File(this, "src/commonMain").isDirectory

    /** Test sources count as well: `jvmTest` would skip a module that only holds integration tests. */
    private fun File.hasPlainJvmSources(): Boolean =
        PLAIN_JVM_SOURCE_REL_DIRS.any { File(this, it).isDirectory }

    /** `:app:` for `app` or `:app`, `:` for the root project (`:`), and nothing when no module is selected. */
    internal fun gradleTaskPrefix(modulePath: String?): String {
        val path = modulePath?.trim().orEmpty()
        return when {
            path.isEmpty() -> ""
            path == ":" -> ":"
            else -> ":${path.removePrefix(":")}:"
        }
    }

    private fun resolveModuleDir(root: File, modulePath: String?): File {
        if (modulePath.isNullOrBlank()) return root
        val rel = modulePath.trim().removePrefix(":").replace(':', File.separatorChar)
        val dir = File(root, rel)
        require(dir.isDirectory) { "Gradle module directory not found for '$modulePath': $dir" }
        return dir
    }

    private fun discoverModuleDirs(root: File): List<File> {
        val dirs = mutableListOf(root)
        val settingsFile = listOf("settings.gradle.kts", "settings.gradle")
            .map { File(root, it) }
            .firstOrNull { it.isFile }
        if (settingsFile != null) {
            val rawText = settingsFile.readText()
            // Strip block and line comments so commented-out `// include(":nested")` is not misread
            val text = rawText
                .replace(Regex("""/\*[\s\S]*?\*/"""), "")
                .replace(Regex("""//[^\n]*"""), "")
            val includeRegex = Regex("""include\s*\(([^)]+)\)|include\s+([^\n]+)""")
            val quotedRegex = Regex("""["'](:?[^"']+)["']""")
            for (match in includeRegex.findAll(text)) {
                val arg = match.groupValues[1].ifBlank { match.groupValues[2] }
                for (q in quotedRegex.findAll(arg)) {
                    val rel = q.groupValues[1].removePrefix(":").replace(':', File.separatorChar)
                    val dir = File(root, rel)
                    if (dir.isDirectory) dirs.add(dir)
                }
            }
        }
        return dirs.distinctBy { it.canonicalPath }
    }

    private fun countJavaFilesInScope(
        canonicalRoot: File,
        modulePath: String?,
        moduleDir: File,
        resolvedExplicitTargets: List<File>,
        includeGlobs: List<String>,
        excludeGlobs: List<String>,
    ): Int {
        val rawJava = if (resolvedExplicitTargets.isNotEmpty()) {
            resolvedExplicitTargets.flatMap { target ->
                if (target.isFile) {
                    if (target.extension == "java") listOf(target) else emptyList()
                } else {
                    walkJavaFiles(target, canonicalRoot)
                }
            }
        } else {
            val moduleDirs = if (modulePath != null) listOf(moduleDir) else discoverModuleDirs(canonicalRoot)
            moduleDirs.flatMap { mod ->
                MAIN_SOURCE_REL_DIRS.flatMap { rel ->
                    val dir = File(mod, rel)
                    if (dir.isDirectory && dir.canonicalFile.toPath().startsWith(canonicalRoot.toPath())) {
                        walkJavaFiles(dir, canonicalRoot)
                    } else {
                        emptyList()
                    }
                }
            }
        }
        return rawJava.map { it.canonicalFile }.distinct().count { file ->
            val rel = canonicalRoot.toPath().relativize(file.toPath()).toString().replace('\\', '/')
            val incOk = includeGlobs.isEmpty() || includeGlobs.any { matchesPathFilter(rel, it, canonicalRoot) }
            val excOk = excludeGlobs.none { matchesPathFilter(rel, it, canonicalRoot) }
            incOk && excOk
        }
    }

    private fun walkKotlinFiles(dir: File, canonicalRoot: File): List<File> {
        val rootPath = canonicalRoot.toPath()
        val modulePaths = discoverModuleDirPaths(canonicalRoot)
        val out = mutableListOf<File>()
        dir.walkTopDown()
            .onEnter { d ->
                !isOmittedDirectory(d, canonicalRoot, modulePaths) &&
                    !java.nio.file.Files.isSymbolicLink(d.toPath()) &&
                    d.canonicalFile.toPath().startsWith(rootPath)
            }
            .forEach { f ->
                if (f.isFile &&
                    f.extension == "kt" &&
                    !java.nio.file.Files.isSymbolicLink(f.toPath()) &&
                    f.canonicalFile.toPath().startsWith(rootPath)
                ) {
                    out.add(f)
                }
            }
        return out
    }

    private fun walkJavaFiles(dir: File, canonicalRoot: File): List<File> {
        val rootPath = canonicalRoot.toPath()
        val modulePaths = discoverModuleDirPaths(canonicalRoot)
        val out = mutableListOf<File>()
        dir.walkTopDown()
            .onEnter { d ->
                !isOmittedDirectory(d, canonicalRoot, modulePaths) &&
                    !java.nio.file.Files.isSymbolicLink(d.toPath()) &&
                    d.canonicalFile.toPath().startsWith(rootPath)
            }
            .forEach { f ->
                if (f.isFile &&
                    f.extension == "java" &&
                    !java.nio.file.Files.isSymbolicLink(f.toPath()) &&
                    f.canonicalFile.toPath().startsWith(rootPath)
                ) {
                    out.add(f)
                }
            }
        return out
    }

    private fun walkTestFiles(dir: File, canonicalRoot: File): List<File> {
        val rootPath = canonicalRoot.toPath()
        val modulePaths = discoverModuleDirPaths(canonicalRoot)
        val out = mutableListOf<File>()
        dir.walkTopDown()
            .onEnter { d ->
                !isOmittedDirectory(d, canonicalRoot, modulePaths) &&
                    !java.nio.file.Files.isSymbolicLink(d.toPath()) &&
                    d.canonicalFile.toPath().startsWith(rootPath)
            }
            .forEach { f ->
                if (f.isFile &&
                    (f.extension == "kt" || f.extension == "java") &&
                    !java.nio.file.Files.isSymbolicLink(f.toPath()) &&
                    f.canonicalFile.toPath().startsWith(rootPath)
                ) {
                    out.add(f)
                }
            }
        return out
    }

    /**
     * Matches [relativePath] against [pattern]. If [pattern] names an existing file or directory
     * under [canonicalRoot], it is matched literally using its lexical path (never following
     * symlinks so excluding a symlink name never excludes its target) and without interpreting
     * glob metacharacters such as `[`, `]`, `{`, `}`.
     */
    internal fun matchesPathFilter(relativePath: String, pattern: String, canonicalRoot: File): Boolean {
        val normalizedPath = relativePath.replace('\\', '/').removePrefix("./")
        val normalizedPattern = pattern.replace('\\', '/').removePrefix("./").removeSuffix("/")
        if (normalizedPattern.isEmpty()) return false
        val rootPath = canonicalRoot.toPath().toAbsolutePath().normalize()
        val candidatePath = runCatching {
            val rawFile = File(pattern)
            if (rawFile.isAbsolute) {
                rawFile.toPath().toAbsolutePath().normalize()
            } else {
                rootPath.resolve(normalizedPattern).normalize()
            }
        }.getOrNull()
        if (candidatePath != null &&
            candidatePath.startsWith(rootPath) &&
            java.nio.file.Files.exists(candidatePath, java.nio.file.LinkOption.NOFOLLOW_LINKS)
        ) {
            val literalRel = rootPath.relativize(candidatePath).toString().replace('\\', '/')
            val isRealDir = java.nio.file.Files.isDirectory(candidatePath, java.nio.file.LinkOption.NOFOLLOW_LINKS)
            return if (isRealDir) {
                normalizedPath == literalRel || normalizedPath.startsWith("$literalRel/")
            } else {
                normalizedPath == literalRel
            }
        }
        return matchesGlob(normalizedPath, normalizedPattern)
    }

    fun matchesGlob(relativePath: String, glob: String): Boolean {
        val normalizedPath = relativePath.replace('\\', '/').removePrefix("./")
        val normalizedGlob = glob.replace('\\', '/').removePrefix("./")
        val matcher = FileSystems.getDefault().getPathMatcher("glob:$normalizedGlob")
        return matcher.matches(Path.of(normalizedPath))
    }

    private fun findAncestorGradleProject(dir: File): File? {
        var cur = dir.parentFile
        var depth = 0
        while (cur != null && depth < 12) {
            if (listOf("settings.gradle.kts", "settings.gradle", "build.gradle.kts", "build.gradle").any { File(cur, it).isFile }) {
                return cur
            }
            cur = cur.parentFile
            depth++
        }
        return null
    }

    private fun isWindows(): Boolean =
        System.getProperty("os.name").lowercase().contains("win")
}
