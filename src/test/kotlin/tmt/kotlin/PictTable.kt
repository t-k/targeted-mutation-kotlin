package tmt.kotlin

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import java.io.File

/** One row of a generated `verification/pict/<name>.tsv` table. */
data class PictRow(private val cells: Map<String, String>) {
    operator fun get(factor: String): String = cells.getValue(factor)
    override fun toString(): String = cells.entries.joinToString(" ") { (factor, value) -> "$factor=$value" }
}

object PictTable {
    fun rows(name: String): List<PictRow> {
        val lines = read("$name.tsv")
        return lines.drop(1).map { PictRow(lines.first().zip(it).toMap()) }
    }

    fun assertContainsRequiredRows(name: String) {
        val table = read("$name.tsv")
        val seed = read("$name.seed.tsv")
        assertTrue(seed.size > 1)
        assertEquals(emptyList<List<String>>(), seed.filter { it !in table })
    }

    private fun read(fileName: String): List<List<String>> =
        File("verification/pict/$fileName").readLines().filter { it.isNotBlank() }.map { it.split('\t') }
}
