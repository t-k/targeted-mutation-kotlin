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
        val buildFile = listOf("build.gradle.kts", "build.gradle")
            .map { File(moduleDir, it) }
            .firstOrNull { it.isFile }
            ?: listOf("build.gradle.kts", "build.gradle")
                .map { File(canonicalRoot, it) }
                .firstOrNull { it.isFile }

        val buildText = buildString {
            buildFile?.let { append(it.readText()).append('\n') }
            // Only inspect Version Catalog and sibling submodules when running at root (`modulePath == null`).
            // When `--module :core` is explicitly selected, avoid falsely classifying a pure JVM module
            // as Android just because `:app` declares AGP in the shared `libs.versions.toml`.
            if (modulePath == null) {
                val libsToml = File(canonicalRoot, "gradle/libs.versions.toml")
                if (libsToml.isFile) append(libsToml.readText()).append('\n')
                for (subDir in discoverModuleDirs(canonicalRoot)) {
                    if (subDir == canonicalRoot) continue
                    listOf("build.gradle.kts", "build.gradle")
                        .map { File(subDir, it) }
                        .firstOrNull { it.isFile }
                        ?.let { append(it.readText()).append('\n') }
                }
            } else if (buildFile != null) {
                // Resolve only aliases actually referenced by the selected module's build script
                val modText = buildFile.readText()
                if (modText.contains("libs.plugins.android") || modText.contains("android {")) {
                    val libsToml = File(canonicalRoot, "gradle/libs.versions.toml")
                    if (libsToml.isFile) append(libsToml.readText()).append('\n')
                }
            }
        }
        val kind = detectProjectKind(
            buildScriptText = buildText,
            kmpPluginAliases = discoverKmpPluginAliases(canonicalRoot),
            hasCommonMain = hasCommonMainSources(canonicalRoot, moduleDir, isModuleSelected = modulePath != null),
        )

        val gradlePrefix = if (modulePath.isNullOrBlank()) "" else {
            val normalized = if (modulePath.startsWith(":")) modulePath else ":$modulePath"
            "$normalized:"
        }
        val defaultTaskName = explicitGradleTask ?: when (kind) {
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
            val moduleDirs = if (modulePath != null) listOf(moduleDir) else discoverModuleDirs(canonicalRoot)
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

        val rawTests = (if (modulePath != null) listOf(moduleDir) else discoverModuleDirs(canonicalRoot))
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
        )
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
     * build script never names the multiplatform plugin.
     */
    internal fun detectProjectKind(
        buildScriptText: String,
        kmpPluginAliases: Set<String> = emptySet(),
        hasCommonMain: Boolean = false,
    ): ProjectKind = when {
        buildScriptText.contains("com.android.application") ||
            buildScriptText.contains("com.android.library") ||
            buildScriptText.contains("com.android.dynamic-feature") ||
            buildScriptText.contains("libs.plugins.android.") ||
            Regex("""\bandroid\s*\{""").containsMatchIn(buildScriptText) -> ProjectKind.ANDROID_GRADLE
        buildScriptText.contains("kotlin(\"multiplatform\")") ||
            buildScriptText.contains("org.jetbrains.kotlin.multiplatform") ||
            referencesPluginAlias(buildScriptText, kmpPluginAliases + DEFAULT_KMP_PLUGIN_ALIAS) ||
            hasCommonMain -> ProjectKind.KMP_GRADLE
        else -> ProjectKind.JVM_GRADLE
    }

    private const val KMP_PLUGIN_ID = "org.jetbrains.kotlin.multiplatform"
    private const val DEFAULT_KMP_PLUGIN_ALIAS = "kotlin.multiplatform"
    private val PLUGIN_NOT_APPLIED = Regex("""\bapply\s*\(?\s*false\b""")
    private val TOML_TABLE_HEADER = Regex("""^\s*\[([^\[\]]+)]\s*(?:#.*)?$""")
    private val TOML_KEY_VALUE = Regex("""^\s*["']?([A-Za-z0-9_.\-]+)["']?\s*=\s*(.+)$""")
    private val KMP_PLUGIN_ID_VALUE = Regex("""["']${Regex.escape(KMP_PLUGIN_ID)}(?::[^"']*)?["']""")

    /**
     * Matches applied `<catalog>.plugins.<alias>` accessors, excluding commented-out lines, `apply false`
     * declarations, and longer aliases that merely share the prefix.
     */
    private fun referencesPluginAlias(buildScriptText: String, aliases: Set<String>): Boolean {
        val lines = buildScriptText.lines()
            .map { it.substringBefore("//") }
            .filterNot { PLUGIN_NOT_APPLIED.containsMatchIn(it) }
        return aliases.any { alias ->
            val accessor = Regex("""\b\w+\.plugins\.${Regex.escape(alias)}(?!\w)(?!\.(?!get\b|asProvider\b)\w)""")
            lines.any { accessor.containsMatchIn(it) }
        }
    }

    /**
     * Returns the aliases mapped to the Kotlin Multiplatform plugin in `[plugins]`, in type-safe accessor form
     * (`kotlin-multiplatform` and `kotlin_multiplatform` both become `kotlin.multiplatform`).
     */
    internal fun parseKmpPluginAliases(versionCatalogText: String): Set<String> {
        val aliases = LinkedHashSet<String>()
        var inPlugins = false
        for (line in versionCatalogText.lines()) {
            val header = TOML_TABLE_HEADER.find(line)
            if (header != null) {
                inPlugins = header.groupValues[1].trim() == "plugins"
                continue
            }
            if (!inPlugins) continue
            val (key, value) = TOML_KEY_VALUE.find(line)?.destructured ?: continue
            if (KMP_PLUGIN_ID_VALUE.containsMatchIn(value.substringBefore('#'))) {
                aliases.add(key.removeSuffix(".id").replace('-', '.').replace('_', '.'))
            }
        }
        return aliases
    }

    private fun discoverKmpPluginAliases(root: File): Set<String> =
        File(root, "gradle").listFiles { f -> f.isFile && f.name.endsWith(".versions.toml") }
            .orEmpty()
            .flatMap { parseKmpPluginAliases(it.readText()) }
            .toSet()

    /**
     * Without an explicit module, submodules only count when the build has no plain JVM/Android `src/main` sources:
     * a mixed build must keep running `test` instead of silently skipping its JVM modules.
     */
    private fun hasCommonMainSources(root: File, moduleDir: File, isModuleSelected: Boolean): Boolean {
        fun File.hasCommonMain() = File(this, "src/commonMain").isDirectory
        if (moduleDir.hasCommonMain()) return true
        if (isModuleSelected) return false
        val modules = discoverModuleDirs(root)
        val hasPlainModule = modules.any { File(it, "src/main/kotlin").isDirectory || File(it, "src/main/java").isDirectory }
        return !hasPlainModule && modules.any { it.hasCommonMain() }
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
