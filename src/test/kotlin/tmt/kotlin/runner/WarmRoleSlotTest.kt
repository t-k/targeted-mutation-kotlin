package tmt.kotlin.runner

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.api.parallel.ResourceLock
import org.junit.jupiter.api.parallel.Resources
import java.io.File

@ResourceLock(Resources.SYSTEM_PROPERTIES)
class WarmRoleSlotTest {
    @Test
    fun roleIsolationReuseAndCollection(@TempDir home: File) {
        val previous = System.setProperty("user.home", home.absolutePath)
        try {
            val root = home.resolve("project").apply { mkdir() }
            val large = root.resolve("large.bin").apply { writeBytes(ByteArray(1024 * 1024 + 1)) }
            val file = root.resolve("Test.kt").apply { writeText("val n = 1") }
            val cache = home.resolve(".cache/tmt-kotlin/ws")
            fun prune() = WorkspaceSnapshot.pruneStaleWarmCaches(cache, ttlMillis = 1, nowMillis = System.currentTimeMillis() + 10000)
            WorkspaceSnapshot.acquireWarm(root).use { probe ->
                assertEquals("slot-0", probe.snapshotDir.name)
                for (role in listOf("source", "audit")) {
                    fun acquire() = WorkspaceSnapshot.acquireWarm(root, role = role, maxSlots = 1)
                    val slot = acquire().use { first ->
                        val dir = first.snapshotDir
                        assertEquals(probe.snapshotDir.parentFile.resolve("$role-slot-0"), dir)
                        acquire().use { fallback -> assertFalse(fallback.snapshotDir.parentFile == dir.parentFile) }
                        WorkspaceSnapshot.acquireWarm(root, role = role).use { second ->
                            assertEquals("$role-slot-1", second.snapshotDir.name)
                            assertEquals(0, prune())
                        }
                        dir
                    }
                    val largeStamp = slot.resolve(large.name).lastModified()
                    val bytes = large.readBytes()
                    bytes[bytes.lastIndex]++
                    large.writeBytes(bytes)
                    assertTrue(large.setLastModified(largeStamp))
                    val stamp = slot.resolve(file.name).lastModified()
                    val updated = if (role == "source") "val n = 2" else "val n = 3"
                    file.writeText(updated)
                    assertTrue(file.setLastModified(stamp))
                    assertEquals(stamp, file.lastModified())
                    acquire().use {
                        assertEquals(slot, it.snapshotDir)
                        assertTrue(bytes.contentEquals(it.fileFor(large.name).readBytes()))
                        assertEquals(updated, it.fileFor(file.name).readText())
                    }
                    assertEquals(2, prune())
                    assertFalse(slot.exists())
                    assertTrue(probe.snapshotDir.exists())
                }
            }
        } finally {
            System.setProperty("user.home", previous)
        }
    }
}
