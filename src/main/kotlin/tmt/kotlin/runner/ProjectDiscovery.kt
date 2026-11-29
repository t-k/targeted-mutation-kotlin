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
)

/**
 * Discovers JVM, Android, and Kotlin Multiplatform Gradle projects and their Kotlin source files.
 */
object ProjectDiscovery {
    private val EXCLUDED_DIRS = setOf(
        ".git", ".gradle", ".idea", ".kotlin", ".worktree", ".superpowers", ".claude",
        "build", "out", "node_modules", "docs.local",
    )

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

    fun discover(
        rootDir: File,
        modulePath: String? = null,
        androidVariant: String = "debug",
        explicitGradleTask: String? = null,
        explicitPaths: List<String> = emptyList(),
        includeGlobs: List<String> = emptyList(),
        excludeGlobs: List<String> = emptyList(),
    ): DiscoveredProject {
        val canonicalRoot = rootDir.canonicalFile
        require(canonicalRoot.isDirectory) { "Project root does not exist or is not a directory: $rootDir" }

        val hasRootGradleFile = listOf("build.gradle.kts", "build.gradle", "settings.gradle.kts", "settings.gradle")
            .any { File(canonicalRoot, it).isFile }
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
        val kind = detectProjectKind(buildText)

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

        val rawSources = if (explicitPaths.isNotEmpty()) {
            explicitPaths.flatMap { p ->
                val target = File(canonicalRoot, p)
                if (!target.exists()) {
                    throw IllegalArgumentException("Specified path does not exist: $p")
                }
                if (target.isFile) listOf(target) else walkKotlinFiles(target)
            }
        } else {
            val moduleDirs = if (modulePath != null) listOf(moduleDir) else discoverModuleDirs(canonicalRoot)
            moduleDirs.flatMap { mod ->
                MAIN_SOURCE_REL_DIRS.flatMap { rel ->
                    val dir = File(mod, rel)
                    if (dir.isDirectory) walkKotlinFiles(dir) else emptyList()
                }
            }
        }

        val rawTests = (if (modulePath != null) listOf(moduleDir) else discoverModuleDirs(canonicalRoot))
            .flatMap { mod ->
                TEST_SOURCE_REL_DIRS.flatMap { rel ->
                    val dir = File(mod, rel)
                    if (dir.isDirectory) walkTestFiles(dir) else emptyList()
                }
            }

        val canonicalRawSources = rawSources.map { it.canonicalFile }.distinct()
        val afterInclude = if (includeGlobs.isEmpty()) {
            canonicalRawSources
        } else {
            canonicalRawSources.filter { file ->
                val rel = canonicalRoot.toPath().relativize(file.toPath()).toString().replace('\\', '/')
                includeGlobs.any { matchesGlob(rel, it) }
            }
        }
        if (includeGlobs.isNotEmpty() && afterInclude.isEmpty()) {
            throw IllegalArgumentException(
                "No Kotlin source files matched --include pattern(s): ${includeGlobs.joinToString(", ")}",
            )
        }
        val filteredSources = afterInclude
            .filter { file ->
                val rel = canonicalRoot.toPath().relativize(file.toPath()).toString().replace('\\', '/')
                excludeGlobs.none { matchesGlob(rel, it) }
            }
            .sortedBy { it.path }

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

    internal fun detectProjectKind(buildScriptText: String): ProjectKind = when {
        buildScriptText.contains("com.android.application") ||
            buildScriptText.contains("com.android.library") ||
            buildScriptText.contains("com.android.dynamic-feature") ||
            buildScriptText.contains("libs.plugins.android.") ||
            Regex("""\bandroid\s*\{""").containsMatchIn(buildScriptText) -> ProjectKind.ANDROID_GRADLE
        buildScriptText.contains("kotlin(\"multiplatform\")") ||
            buildScriptText.contains("org.jetbrains.kotlin.multiplatform") -> ProjectKind.KMP_GRADLE
        else -> ProjectKind.JVM_GRADLE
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
            val text = settingsFile.readText()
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

    private fun walkKotlinFiles(dir: File): List<File> {
        val out = mutableListOf<File>()
        dir.walkTopDown()
            .onEnter { d -> d.name !in EXCLUDED_DIRS && !java.nio.file.Files.isSymbolicLink(d.toPath()) }
            .forEach { f ->
                if (f.isFile && f.extension == "kt" && !java.nio.file.Files.isSymbolicLink(f.toPath())) {
                    out.add(f)
                }
            }
        return out
    }

    private fun walkTestFiles(dir: File): List<File> {
        val out = mutableListOf<File>()
        dir.walkTopDown()
            .onEnter { d -> d.name !in EXCLUDED_DIRS && !java.nio.file.Files.isSymbolicLink(d.toPath()) }
            .forEach { f ->
                if (f.isFile && (f.extension == "kt" || f.extension == "java") && !java.nio.file.Files.isSymbolicLink(f.toPath())) {
                    out.add(f)
                }
            }
        return out
    }

    fun matchesGlob(relativePath: String, glob: String): Boolean {
        val normalizedPath = relativePath.replace('\\', '/')
        val normalizedGlob = glob.replace('\\', '/')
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
