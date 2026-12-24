package tmt.kotlin.campaign

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import tmt.kotlin.model.EvidenceTag
import tmt.kotlin.model.Finding
import tmt.kotlin.model.FindingStatus
import java.io.File

/** Journals of several campaigns joined into one file, as after `cat a.jsonl b.jsonl`; see `verification/tla/CheckpointSegments.tla`. */
class CheckpointSegmentsTest {
    private enum class Section { OWN, FOREIGN }

    /** Every order of up to four sections; each holds a record of its own and a verdict on the shared mutant. */
    @Test
    fun `only records below a matching header are reused, before and after resuming`(@TempDir tmp: File) {
        val orders = (1..4).flatMap { length ->
            (0 until (1 shl length)).map { bits -> List(length) { if (bits shr it and 1 == 1) Section.FOREIGN else Section.OWN } }
        }
        for ((n, order) in orders.withIndex()) {
            val file = tmp.resolve("cp$n.jsonl")
            order.forEachIndexed { i, section ->
                val part = tmp.resolve("part.jsonl").apply { delete() }
                val journal = CheckpointJournal(part, if (section == Section.OWN) "own" else "foreign", mapOf("tests" to section.name))
                journal.append(finding("r$i", FindingStatus.KILLED))
                journal.append(finding("shared", if (section == Section.OWN) FindingStatus.KILLED else FindingStatus.ASSERTION_GAP))
                file.appendText(part.readText())
            }
            val journal = CheckpointJournal(file, "own", mapOf("tests" to "OWN"))
            val startsWithOwn = order.first() == Section.OWN
            val reusable = if (startsWithOwn) order.indices.filter { order[it] == Section.OWN }.map { "r$it" }.toSet() + "shared" else emptySet()

            val loaded = journal.loadCompletedWithDiagnostics()
            assertEquals(reusable, loaded.completed.keys, "$order")
            assertTrue(loaded.completed.values.all { it.status == FindingStatus.KILLED }, "$order: ${loaded.completed}")
            assertEquals(Section.FOREIGN !in order, loaded.isContextVerified, "$order")
            assertEquals(!startsWithOwn, loaded.mismatchReasons.isNotEmpty(), "$order")

            journal.resetIfMismatched()
            journal.append(finding("new", FindingStatus.KILLED))
            assertEquals(reusable + "new", CheckpointJournal(file, "own").loadCompleted().keys, "$order after resuming")
            val before = file.readText()
            journal.resetIfMismatched()
            assertEquals(before, file.readText(), "A second resume adds nothing: $order")
        }
    }

    @Test
    fun `a section that was cut off without a line break does not swallow the next header`(@TempDir tmp: File) {
        val file = tmp.resolve("cp.jsonl")
        CheckpointJournal(file, "own").append(finding("a", FindingStatus.KILLED))
        file.appendText("#tmt-context:foreign\n{\"id\":\"cut")
        val journal = CheckpointJournal(file, "own")
        journal.resetIfMismatched()
        journal.append(finding("b", FindingStatus.KILLED))
        assertEquals(setOf("a", "b"), CheckpointJournal(file, "own").loadCompleted().keys)
        assertFalse(CheckpointJournal(file, "own").loadCompletedWithDiagnostics().isContextVerified)
    }

    /** `cat` glues the first header of the second file to the last line of the first when that has no line break. */
    @Test
    fun `records behind a header that is glued to another line are not reused`(@TempDir tmp: File) {
        fun journal(name: String, fingerprint: String, vararg ids: String): String {
            val part = tmp.resolve(name).apply { delete() }
            for (id in ids) CheckpointJournal(part, fingerprint, mapOf("tests" to fingerprint)).append(finding(id, FindingStatus.KILLED))
            return part.readText()
        }
        val own = journal("own", "own", "a", "b")
        val headerOnly = own.lineSequence().first()
        val foreign = journal("foreign", "foreign", "x", "y")
        val cases = mapOf(
            own.removeSuffix("\n") + foreign to setOf("a"),
            own.dropLast(20) + foreign to setOf("a"),
            headerOnly + foreign to emptySet(),
            headerOnly.dropLast(3) + foreign to emptySet(),
            // The glued header may be right, but nothing proves that it is complete.
            own.removeSuffix("\n") + journal("more", "own", "c") to setOf("a"),
            own.removeSuffix("\n") + foreign + journal("more", "own", "c") to setOf("a", "c"),
            own.removeSuffix("\n") + foreign.removeSuffix("\n") + journal("more", "own", "c") to setOf("a"),
        )
        for ((text, reusable) in cases) {
            val file = tmp.resolve("cp.jsonl").apply { writeText(text) }
            val loaded = CheckpointJournal(file, "own").loadCompletedWithDiagnostics()
            assertEquals(reusable, loaded.completed.keys, text)
            assertFalse(loaded.isContextVerified, text)
            val resumed = CheckpointJournal(file, "own", mapOf("tests" to "own"))
            resumed.resetIfMismatched()
            resumed.append(finding("new", FindingStatus.KILLED))
            assertEquals(reusable + "new", CheckpointJournal(file, "own").loadCompleted().keys, text)
        }
    }

    @Test
    fun `source text that mentions the header prefix is no section boundary`(@TempDir tmp: File) {
        val file = tmp.resolve("cp.jsonl")
        val journal = CheckpointJournal(file, "own")
        journal.append(finding("a", FindingStatus.KILLED).copy(expression = "x == \"#tmt-context:foreign\""))
        journal.append(finding("b", FindingStatus.KILLED))
        val before = file.readText()
        journal.resetIfMismatched()
        assertEquals(before, file.readText())
        val loaded = journal.loadCompletedWithDiagnostics()
        assertEquals(setOf("a", "b"), loaded.completed.keys)
        assertTrue(loaded.isContextVerified)
    }

    private fun finding(id: String, status: FindingStatus) = Finding(
        id = id, status = status, evidence = EvidenceTag.REPLAYED, file = "A.kt", line = 1, column = 1, rule = "comparison-boundary", expression = "a < b", mutation = "a <= b",
    )
}
