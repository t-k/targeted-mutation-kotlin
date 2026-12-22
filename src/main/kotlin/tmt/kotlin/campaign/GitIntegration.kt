package tmt.kotlin.campaign

import tmt.kotlin.ast.LineRange
import tmt.kotlin.model.FindingId
import tmt.kotlin.model.MutationCandidate
import tmt.kotlin.model.SourceSpan
import tmt.kotlin.runner.ProcessRunner
import java.io.File
import java.security.MessageDigest

data class GitDiffScope(
    val changedLineRangesByFile: Map<String, List<LineRange>>,
    val untrackedKotlinFiles: Set<String>,
    val changedTestFiles: Set<String>,
)

/**
 * Git integration for `--since REV` and `--undo-changes` (UNTESTED CHANGE).
 */
object GitIntegration {
    private val HUNK_HEADER_REGEX = Regex("""^@@ -(\d+)(?:,(\d+))? \+(\d+)(?:,(\d+))? @@""")
    private val HEX_OID_REGEX = Regex("""^[0-9a-fA-F]{40,64}$""")

    /**
     * Validates [sinceRev] against option injection (leading `-`, blank, or control chars)
     * and resolves it once to a canonical commit OID using `git rev-parse --verify --end-of-options`.
     */
    fun resolveRevision(rootDir: File, sinceRev: String): String {
        val trimmed = sinceRev.trim()
        require(trimmed.isNotEmpty()) {
            "Invalid --since revision: revision must not be blank"
        }
        require(!trimmed.startsWith("-")) {
            "Invalid --since revision '$sinceRev': revisions must not start with '-'"
        }
        require(trimmed.none { it.code < 0x20 || it.code == 0x7f }) {
            "Invalid --since revision: control characters are not allowed"
        }
        val res = ProcessRunner.run(
            command = listOf("git", "rev-parse", "--verify", "--quiet", "--end-of-options", "${trimmed}^{commit}"),
            workingDir = rootDir,
            timeoutSeconds = 15L,
        )
        val oid = res.stdout.trim()
        if (res.exitCode != 0 || !HEX_OID_REGEX.matches(oid)) {
            require(!isOutsideGitRepository(rootDir)) {
                "Invalid --since revision '$sinceRev': Not a Git repository: '${rootDir.path}'. " +
                    "--since compares against Git history; run inside a Git work tree or omit --since."
            }
            val hint = if (trimmed.contains("..")) {
                " Range syntax like '$trimmed' is not supported; pass a single commit or \"\$(git merge-base origin/main HEAD)\"."
            } else ""
            throw IllegalArgumentException(
                "Invalid --since revision '$sinceRev': unable to resolve commit.${hint}",
            )
        }
        return oid
    }

    private fun isOutsideGitRepository(dir: File): Boolean {
        val res = ProcessRunner.run(listOf("git", "rev-parse", "--git-dir"), workingDir = dir, timeoutSeconds = 15L)
        // Git also fails here for a repository owned by another user, which is a different problem.
        return res.exitCode != 0 && !res.timedOut && !res.stderr.contains("dubious ownership")
    }

    private fun sha256Hex(s: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
        return digest.digest(s.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
    }

    private fun normalizeLineEndings(s: String): String =
        s.replace("\r\n", "\n").replace("\r", "\n")

    private fun textDiffCommand(resolvedOid: String, vararg extraArgs: String): List<String> = buildList {
        add("git")
        add("-c")
        add("core.quotepath=false")
        add("diff")
        add("--relative")
        add("--src-prefix=a/")
        add("--dst-prefix=b/")
        add("--no-ext-diff")
        add("--no-textconv")
        add("--text")
        add("-U0")
        add("--no-color")
        add(resolvedOid)
        add("--")
        addAll(extraArgs)
    }

    fun computeDiffScope(rootDir: File, sinceRev: String): GitDiffScope {
        val resolvedOid = resolveRevision(rootDir, sinceRev)
        val diffRes = ProcessRunner.run(
            command = textDiffCommand(resolvedOid, "*.kt"),
            workingDir = rootDir,
            timeoutSeconds = 30L,
        )
        require(diffRes.exitCode == 0) {
            "git diff failed for revision '$sinceRev': ${diffRes.stderr.trim()}"
        }

        val ranges = mutableMapOf<String, MutableList<LineRange>>()
        var currentFile: String? = null
        for (line in diffRes.stdout.lines()) {
            if (line.startsWith("+++ b/")) {
                currentFile = line.removePrefix("+++ b/").trim()
            } else if (line.startsWith("@@ ") && currentFile != null) {
                val m = HUNK_HEADER_REGEX.find(line) ?: continue
                val newStart = m.groupValues[3].toInt()
                val newCount = m.groupValues[4].toIntOrNull() ?: 1
                if (newCount > 0) {
                    ranges.getOrPut(currentFile) { mutableListOf() }
                        .add(LineRange(newStart, newStart + newCount - 1))
                }
            }
        }

        val untrackedRes = ProcessRunner.run(
            command = listOf("git", "-c", "core.quotepath=false", "ls-files", "--others", "--exclude-standard"),
            workingDir = rootDir,
            timeoutSeconds = 30L,
        )
        val untracked = untrackedRes.stdout.lines()
            .map { it.trim() }
            .filter { it.endsWith(".kt") }
            .toSet()

        val changedTests = ranges.keys.filter { path ->
            path.endsWith(".kt") && (
                path.contains("/src/test/") ||
                    path.contains("/src/androidTest/") ||
                    path.contains("/src/commonTest/") ||
                    path.contains("/src/jvmTest/") ||
                    path.startsWith("src/test/")
                )
        }.toSet()

        return GitDiffScope(
            changedLineRangesByFile = ranges,
            untrackedKotlinFiles = untracked,
            changedTestFiles = changedTests,
        )
    }

    /**
     * Generates `git-revert` candidates that revert each modified hunk in tracked Kotlin files
     * back to [sinceRev] to detect `UNTESTED CHANGE`.
     */
    fun buildUndoChangeCandidates(
        rootDir: File,
        sinceRev: String,
        targetRelativeFiles: List<String>,
    ): List<MutationCandidate> {
        val resolvedOid = resolveRevision(rootDir, sinceRev)
        // Pre-filter to only files changed since `resolvedOid` using `-z` (NUL-delimited, handles non-ASCII and spaces)
        val changedNamesRes = ProcessRunner.run(
            command = listOf("git", "diff", "--relative", "--name-only", "-z", resolvedOid, "--"),
            workingDir = rootDir,
            timeoutSeconds = 15L,
        )
        val changedFileSet: Set<String>? = if (changedNamesRes.exitCode == 0) {
            changedNamesRes.stdout.split('\u0000')
                .map { it.trim().replace('\\', '/') }
                .filter { it.isNotEmpty() }
                .toSet()
        } else {
            null
        }

        val candidates = mutableListOf<MutationCandidate>()
        for (relPath in targetRelativeFiles) {
            val normalizedRel = relPath.replace('\\', '/')
            if (changedFileSet != null && normalizedRel !in changedFileSet) continue
            val oldRes = ProcessRunner.run(
                command = listOf("git", "show", "$resolvedOid:./$relPath"),
                workingDir = rootDir,
                timeoutSeconds = 15L,
            )
            if (oldRes.exitCode != 0) continue // newly added file
            val currentFile = File(rootDir, relPath)
            if (!currentFile.isFile) continue
            val currentText = currentFile.readText()
            if (currentText == oldRes.stdout) continue

            val diffRes = ProcessRunner.run(
                command = textDiffCommand(resolvedOid, relPath),
                workingDir = rootDir,
                timeoutSeconds = 15L,
            )
            if (diffRes.exitCode != 0) continue

            val curLines = currentText.split('\n')
            val oldLines = oldRes.stdout.split('\n')
            var hunkIndex = 0
            val contentOccurrences = mutableMapOf<String, Int>()
            for (line in diffRes.stdout.lines()) {
                val m = HUNK_HEADER_REGEX.find(line) ?: continue
                val oldStart = m.groupValues[1].toInt()
                val oldCount = m.groupValues[2].toIntOrNull() ?: 1
                val newStart = m.groupValues[3].toInt()
                val newCount = m.groupValues[4].toIntOrNull() ?: 1
                if (newCount == 0 && oldCount == 0) continue

                val startLine = maxOf(1, newStart)
                val endLine = if (newCount == 0) startLine else maxOf(startLine, newStart + newCount - 1)

                val oldSlice = if (oldCount == 0) {
                    ""
                } else {
                    val fromIdx = (oldStart - 1).coerceIn(0, oldLines.size)
                    val toIdx = (fromIdx + oldCount).coerceIn(fromIdx, oldLines.size)
                    oldLines.subList(fromIdx, toIdx).joinToString("\n")
                }

                // Compute exact byte/char span including line terminators so pure deletions (+N,0)
                // and pure insertions (-M,0) round-trip cleanly without concatenating adjacent lines.
                val (startOffset, endOffset, replacement) = when {
                    newCount == 0 -> {
                        // Pure deletion hunk: old lines were removed after line `newStart` (0 means start of file)
                        val insertPos = if (newStart == 0) 0 else lineAfterNewlineOffset(currentText, newStart)
                        val needsLeadingNl = newStart > 0 && insertPos == currentText.length && currentText.isNotEmpty() && !currentText.endsWith("\n")
                        val needsTrailingNl = insertPos < currentText.length || currentText.endsWith("\n")
                        val rep = (if (needsLeadingNl) "\n" else "") + oldSlice + (if (needsTrailingNl) "\n" else "")
                        Triple(insertPos, insertPos, rep)
                    }
                    oldCount == 0 -> {
                        // Pure insertion hunk: remove inserted lines including trailing newline
                        val sOff = lineStartOffset(currentText, startLine)
                        val eOff = lineAfterNewlineOffset(currentText, endLine)
                        Triple(sOff, eOff, "")
                    }
                    else -> {
                        // Modification hunk: replace new lines with old lines
                        val sOff = lineStartOffset(currentText, startLine)
                        val eOff = lineEndOffset(currentText, endLine)
                        Triple(sOff, eOff, oldSlice)
                    }
                }
                val newSlice = currentText.substring(startOffset, endOffset)
                val suppression = FindingId.findInlineSuppression(
                    lines = curLines,
                    lineNumber = startLine,
                    rule = "git-revert",
                    column = null,
                )
                val hunkIdx = hunkIndex++
                val normNew = normalizeLineEndings(newSlice)
                val normRep = normalizeLineEndings(replacement)
                val contentKey = "${sha256Hex(normNew)}:${sha256Hex(normRep)}"
                val sameContentIdx = contentOccurrences.getOrDefault(contentKey, 0)
                contentOccurrences[contentKey] = sameContentIdx + 1

                val id = FindingId.compute(
                    relativeFile = relPath,
                    enclosingScope = "<git-hunk>",
                    rule = "git-revert",
                    expression = "hunk:$contentKey",
                    mutation = "revert-hunk",
                    occurrenceInScope = sameContentIdx,
                )
                val legacyId = FindingId.compute(
                    relativeFile = relPath,
                    enclosingScope = "<git-hunk>",
                    rule = "git-revert",
                    expression = newSlice.take(120),
                    mutation = "revert to $sinceRev",
                    occurrenceInScope = hunkIdx,
                ).takeIf { it != id }
                val isAddedOnly = oldCount == 0 && newCount > 0
                val isDeletedOnly = newCount == 0 && oldCount > 0
                val snippetExpr = when {
                    isDeletedOnly -> {
                        val compactOld = FindingId.normalizeCodePreservingLiterals(oldSlice).take(100)
                        if (compactOld.isNotEmpty()) "<deleted: $compactOld>" else "<deleted lines at $startLine>"
                    }
                    else -> FindingId.normalizeCodePreservingLiterals(newSlice).take(120).ifEmpty { "<changed lines at $startLine>" }
                }
                val mutationLabel = if (isAddedOnly) {
                    "remove added lines (addedOnly)"
                } else {
                    "revert hunk"
                }
                candidates.add(
                    MutationCandidate(
                        id = id,
                        file = relPath,
                        span = SourceSpan(
                            startLine = startLine,
                            startColumn = 1,
                            endLine = endLine,
                            endColumn = 1,
                            startOffset = startOffset,
                            endOffset = endOffset,
                        ),
                        enclosingScope = "<git-hunk>",
                        rule = "git-revert",
                        expression = snippetExpr,
                        mutation = mutationLabel,
                        replacementText = replacement,
                        probeSpec = null,
                        legacyId = legacyId,
                        inlineSuppression = suppression,
                    ),
                )
            }
        }
        return candidates
    }

    fun readFileAtRevision(rootDir: File, rev: String, relPath: String): String? {
        val resolvedOid = runCatching { resolveRevision(rootDir, rev) }.getOrNull() ?: return null
        val res = ProcessRunner.run(
            command = listOf("git", "show", "$resolvedOid:./$relPath"),
            workingDir = rootDir,
            timeoutSeconds = 15L,
        )
        return if (res.exitCode == 0) res.stdout else null
    }

    private fun lineStartOffset(text: String, lineNumber: Int): Int {
        if (lineNumber <= 1) return 0
        var line = 1
        for (i in text.indices) {
            if (text[i] == '\n') {
                line++
                if (line == lineNumber) return i + 1
            }
        }
        return text.length
    }

    private fun lineEndOffset(text: String, lineNumber: Int): Int {
        var line = 1
        for (i in text.indices) {
            if (text[i] == '\n') {
                if (line == lineNumber) return i
                line++
            }
        }
        return text.length
    }

    private fun lineAfterNewlineOffset(text: String, lineNumber: Int): Int {
        var line = 1
        for (i in text.indices) {
            if (text[i] == '\n') {
                if (line == lineNumber) return i + 1
                line++
            }
        }
        return text.length
    }
}
