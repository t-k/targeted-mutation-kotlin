package tmt.kotlin.campaign

import org.jetbrains.kotlin.com.intellij.psi.PsiElement
import org.jetbrains.kotlin.psi.KtClassBody
import org.jetbrains.kotlin.psi.KtClassOrObject
import org.jetbrains.kotlin.psi.KtFile
import org.jetbrains.kotlin.psi.KtNamedFunction
import org.jetbrains.kotlin.psi.KtSecondaryConstructor
import tmt.kotlin.ast.InstrumentedSource
import tmt.kotlin.ast.KotlinPsiParser

/** Maps Kotlin compiler errors in instrumented sources back to the probes that caused them. */
internal object ProbeCompileErrors {
    /** `e: file:///p/App.kt:1:44 msg` (Kotlin 1.8+) or `e: /p/App.kt: (1, 44): msg` (older compilers). */
    private val ERROR_LOCATION = Regex("""^\s*e: (?:file://)?(.+?\.kt):(?:(\d+):(\d+)| \((\d+), (\d+)\))""", RegexOption.MULTILINE)

    /**
     * Probe sites that contain an error position, given the instrumented text by relative path. Only the innermost
     * probe is blamed; if an outer one is at fault, the next compilation reports the position again without the inner one.
     */
    fun sitesWithErrors(compilerOutput: String, sources: Map<String, InstrumentedSource>): Set<Int> =
        locatedErrors(compilerOutput, sources).map { it.siteId }.toSet()

    /**
     * Sites whose only errors say that the unprobed text of the mutant calls something that does not exist, such as
     * `-` on two strings. The changed source code has the same text in the same place, so building it would fail too.
     * Arithmetic probes type their operands beforehand, which can only rule out a mutant if the receiver has no such operator:
     * the literal of `a - 1` may still fit a `minus(Long)`.
     *
     * An error in the original code of a site means that a probe broke that code, for example by hiding a smart cast. The mutant
     * may fail for the same reason, so it needs a source check, even if the error is blamed on a probe further inside. The
     * same applies within a logical probe: its operands no longer see what the left one proves, which only the mutant may need.
     * It also applies after a probe that can hide a smart cast from the rest of the function, such as `if (!isCircle(s)) return`.
     */
    fun nonViableSites(compilerOutput: String, sources: Map<String, InstrumentedSource>): Set<Int> {
        val errors = locatedErrors(compilerOutput, sources)
        val files = mutableMapOf<InstrumentedSource, KtFile>()
        return errors.groupBy { it.siteId }.filter { (siteId, own) ->
            val source = own.first().source
            val range = source.siteRanges.getValue(siteId)
            own.all { it.isInMutant && it.isConclusive } &&
                errors.none { it.source === source && it.offset in range && !it.isInMutant } &&
                source.logicalSites.none { it != siteId && range.first in source.siteRanges.getValue(it) } &&
                !followsCastHidingProbe(source, range) { files.getOrPut(source) { KotlinPsiParser.parse("Probed.kt", source.text) } }
        }.keys
    }

    private fun followsCastHidingProbe(source: InstrumentedSource, range: IntRange, file: () -> KtFile): Boolean {
        val before = source.castHidingSites.map { source.siteRanges.getValue(it) }.filter { it.last < range.first }
        if (before.isEmpty()) return false
        val start = flowStart(file(), range.first)
        return before.any { it.first >= start }
    }

    /** Where the code starts that runs before [offset] in the same function, or in the constructor of the same class. */
    private fun flowStart(file: KtFile, offset: Int): Int {
        val path = generateSequence(file.findElementAt(offset)) { it.parent }.takeWhile { it !is KtFile }.toList().asReversed()
        val inClasses = path.takeWhile { it is KtClassOrObject || it is KtClassBody }
        val member: PsiElement? = path.getOrNull(inClasses.size)
        val scope = if (member is KtNamedFunction || member is KtSecondaryConstructor || inClasses.isEmpty()) member else inClasses.last { it is KtClassOrObject }
        return scope?.textRange?.startOffset ?: 0
    }

    /** [siteId] is the innermost probe around [offset], and [isInMutant] tells whether its own mutant is there. */
    private class LocatedError(
        val source: InstrumentedSource,
        val offset: Int,
        val siteId: Int,
        val isInMutant: Boolean,
        val isConclusive: Boolean,
    )

    /** Messages of K1 and K2; type mismatches are left out because the probe itself may cause them. */
    private val UNRESOLVED = Regex("unresolved reference", RegexOption.IGNORE_CASE)
    private val INAPPLICABLE = Regex("none of the following (functions|candidates)", RegexOption.IGNORE_CASE)

    fun firstLocation(output: String): Pair<String, String>? {
        val (path, line, _, oldLine) = ERROR_LOCATION.find(output)?.destructured ?: return null
        return path to line.ifEmpty { oldLine }
    }

    private fun diagnosticLines(output: String, sources: Map<String, InstrumentedSource>) =
        ERROR_LOCATION.findAll(output).mapNotNull { match ->
            val (path, line, _, oldLine) = match.destructured
            val normalized = path.replace('\\', '/').replace("%20", " ")
            val source = sources.entries.filter { normalized == it.key || normalized.endsWith("/${it.key}") }
                .maxByOrNull { it.key.length }?.value ?: return@mapNotNull null
            val start = offsetOf(source.text, line.ifEmpty { oldLine }.toIntOrNull(), 1) ?: return@mapNotNull null
            val end = source.text.indexOf('\n', start).let { if (it < 0) source.text.length else it }
            Triple(source, start until end, output.substring(match.range.last + 1).substringBefore('\n'))
        }

    fun hasGateError(output: String, sources: Map<String, InstrumentedSource>): Boolean =
        output.lineSequence().any { "markReached" in it && ("e:" in it || "error" in it.lowercase()) } ||
            diagnosticLines(output, sources).any { (source, line) ->
                ".markReached(" in source.text.substring(line) ||
                    source.gateRanges.values.any { g -> !g.isEmpty() && g.first <= line.last && g.last >= line.first }
            }

    /** Broader attribution is safe only for retries, never for non-viability verdicts. */
    fun retrySites(output: String, sources: Map<String, InstrumentedSource>): Set<Int> = buildSet {
        for ((source, line, message) in diagnosticLines(output, sources)) {
            val lower = message.lowercase()
            val body = if ("missing return statement" in lower || "a 'return' expression required" in lower) {
                val file = KotlinPsiParser.parse("Probed.kt", source.text)
                val offset = line.firstOrNull { !source.text[it].isWhitespace() } ?: line.first
                generateSequence(file.findElementAt(offset)) { it.parent }.filterIsInstance<KtNamedFunction>()
                    .firstOrNull()?.bodyBlockExpression?.textRange
            } else null
            for ((id, range) in source.siteRanges) {
                if (range.first <= line.last && range.last >= line.first ||
                    (body != null && range.first >= body.startOffset && range.last < body.endOffset)) add(id)
            }
        }
    }

    /** A nearby probe is only a retry candidate, never evidence that a mutant is non-viable. */
    fun nearestSite(compilerOutput: String, sources: Map<String, InstrumentedSource>): Int? {
        val match = ERROR_LOCATION.find(compilerOutput) ?: return null
        val (path, line, column, oldLine, oldColumn) = match.destructured
        val normalized = path.replace('\\', '/').replace("%20", " ")
        val source = sources.entries.filter { normalized.endsWith("/${it.key}") }.maxByOrNull { it.key.length }?.value ?: return null
        val offset = offsetOf(source.text, line.ifEmpty { oldLine }.toIntOrNull(), column.ifEmpty { oldColumn }.toIntOrNull()) ?: return null
        return source.siteRanges.entries.filterNot { it.value.isEmpty() }.minWithOrNull(
            compareBy({ kotlin.math.abs(offset - offset.coerceIn(it.value)) }, { it.value.last - it.value.first }),
        )?.key
    }

    private fun locatedErrors(compilerOutput: String, sources: Map<String, InstrumentedSource>): List<LocatedError> =
        ERROR_LOCATION.findAll(compilerOutput).mapNotNull { match ->
            val (path, line, column, oldLine, oldColumn) = match.destructured
            val normalized = path.replace('\\', '/').replace("%20", " ")
            val source = sources.entries.filter { normalized.endsWith("/${it.key}") }.maxByOrNull { it.key.length }?.value
                ?: return@mapNotNull null
            val offset = offsetOf(source.text, line.ifEmpty { oldLine }.toIntOrNull(), column.ifEmpty { oldColumn }.toIntOrNull())
                ?: return@mapNotNull null
            val siteId = source.siteRanges.entries.filter { offset in it.value }.minByOrNull { it.value.last - it.value.first }?.key
                ?: return@mapNotNull null
            val message = compilerOutput.substring(match.range.last + 1).substringBefore('\n')
            LocatedError(
                source = source,
                offset = offset,
                siteId = siteId,
                isInMutant = source.mutantRanges[siteId].orEmpty().any { offset in it },
                // K1 can prefix an overload diagnostic with "Unresolved reference.".
                isConclusive = if (INAPPLICABLE.containsMatchIn(message)) siteId !in source.retypedSites else UNRESOLVED.containsMatchIn(message),
            )
        }.toList()

    /** Null unless the 1-based position lies within its line, whose terminator counts as part of it. */
    private fun offsetOf(text: String, line: Int?, column: Int?): Int? {
        if (line == null || column == null || line < 1 || column < 1) return null
        var lineStart = 0
        repeat(line - 1) {
            lineStart = text.indexOf('\n', lineStart) + 1
            if (lineStart == 0) return null
        }
        val lineEnd = text.indexOf('\n', lineStart).let { if (it < 0) text.lastIndex else it }
        return (lineStart + column - 1).takeIf { it in lineStart..lineEnd }
    }
}
