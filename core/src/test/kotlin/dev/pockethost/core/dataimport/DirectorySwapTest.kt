package dev.pockethost.core.dataimport

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.nio.file.Files
import java.nio.file.Path

class DirectorySwapTest {

    /** Thrown by the test hook to stop [DirectorySwap.replace] the way process death would. */
    private class Crash : Error()

    private lateinit var root: Path
    private lateinit var volume: Path

    @Before
    fun setUp() {
        root = Files.createTempDirectory("ph-swap")
        volume = root.resolve("volumes").resolve("data")
        Files.createDirectories(volume)
        Files.writeString(volume.resolve("old.txt"), "old")
    }

    @After
    fun tearDown() = Trees.deleteTree(root)

    private fun staged(swap: DirectorySwap): Path {
        val s = swap.newStagingDir("import")
        Files.writeString(s.resolve("new.txt"), "new")
        return s
    }

    private fun contents(): Set<String> = volume.toFile().list()?.toSet() ?: emptySet()

    private fun workLeftovers(swap: DirectorySwap): List<String> = swap.workDir.toFile().list()?.toList() ?: emptyList()

    @Test
    fun `replace switches the data and cleans up`() {
        val swap = DirectorySwap(root)
        swap.replace(volume, staged(swap))
        assertEquals(setOf("new.txt"), contents())
        assertEquals(emptyList<String>(), workLeftovers(swap))
        assertEquals(emptyList<String>(), swap.recover())
    }

    @Test
    fun `replace creates a target that did not exist`() {
        val swap = DirectorySwap(root)
        val target = root.resolve("volumes").resolve("fresh")
        swap.replace(target, staged(swap))
        assertEquals("new", Files.readString(target.resolve("new.txt")))
    }

    @Test
    fun `a crash at any step leaves either all old or all new data after recovery`() {
        for (step in DirectorySwap.Step.entries) {
            Trees.deleteTree(root.resolve("volumes")); Trees.deleteTree(root.resolve(DirectorySwap.WORK_DIR))
            Files.createDirectories(volume)
            Files.writeString(volume.resolve("old.txt"), "old")

            val crashing = DirectorySwap(root) { if (it == step) throw Crash() }
            try {
                crashing.replace(volume, staged(crashing))
            } catch (_: Crash) {
            }
            val actions = DirectorySwap(root).recover()
            val after = contents()
            when (step) {
                DirectorySwap.Step.INTENT_WRITTEN -> assertEquals("nothing changed yet: keep the old data ($actions)", setOf("old.txt"), after)
                else -> assertEquals("past the first rename: finish the switch ($actions)", setOf("new.txt"), after)
            }
            assertEquals("no leftovers after recovery at $step", emptyList<String>(), workLeftovers(crashing))
        }
    }

    @Test
    fun `recovery finishes the switch even if an empty volume was recreated meanwhile`() {
        val crashing = DirectorySwap(root) { if (it == DirectorySwap.Step.OLD_MOVED_ASIDE) throw Crash() }
        try { crashing.replace(volume, staged(crashing)) } catch (_: Crash) {}
        Files.createDirectories(volume) // something created the volume again before recovery ran
        DirectorySwap(root).recover()
        assertEquals(setOf("new.txt"), contents())
    }

    @Test
    fun `recovery keeps everything when both old and new data exist`() {
        val crashing = DirectorySwap(root) { if (it == DirectorySwap.Step.OLD_MOVED_ASIDE) throw Crash() }
        try { crashing.replace(volume, staged(crashing)) } catch (_: Crash) {}
        Files.createDirectories(volume)
        Files.writeString(volume.resolve("written-later.txt"), "x")
        val actions = DirectorySwap(root).recover()
        assertTrue(actions.toString(), actions.single().contains("kept both"))
        assertEquals(setOf("written-later.txt"), contents())
        val kept = workLeftovers(crashing)
        assertTrue("old and new data are still there: $kept", kept.any { it.startsWith("replaced-") } && kept.any { it.startsWith("import-") })
    }

    @Test
    fun `leftover staging from an abandoned import is deleted`() {
        val swap = DirectorySwap(root)
        staged(swap)
        assertEquals(1, workLeftovers(swap).size)
        swap.recover()
        assertEquals(emptyList<String>(), workLeftovers(swap))
        assertEquals(setOf("old.txt"), contents())
    }

    @Test
    fun `an intent pointing outside the project is ignored`() {
        val outside = Files.createTempDirectory("ph-outside")
        try {
            Files.writeString(outside.resolve("precious.txt"), "keep")
            val swap = DirectorySwap(root)
            Files.createDirectories(swap.workDir)
            Files.writeString(swap.workDir.resolve("evil.swap"), "target=../${outside.fileName}\nstaged=.data-staging/x\nold=.data-staging/y\n")
            val actions = swap.recover()
            assertTrue(actions.toString(), actions.single().contains("unreadable"))
            assertEquals("keep", Files.readString(outside.resolve("precious.txt")))
        } finally {
            Trees.deleteTree(outside)
        }
    }

    @Test
    fun `merge helper fills in missing files and lets staged files win`() {
        Files.writeString(volume.resolve("shared.txt"), "current")
        Files.createDirectories(volume.resolve("uploads"))
        Files.writeString(volume.resolve("uploads/a.png"), "a")
        Files.createDirectories(volume.resolve("conflict"))
        Files.writeString(volume.resolve("conflict/inner.txt"), "inner")
        val staging = Files.createTempDirectory(root, "staged")
        Files.writeString(staging.resolve("shared.txt"), "imported")
        Files.writeString(staging.resolve("conflict"), "a file now")
        val brought = Trees.fillMissing(volume, staging)
        assertEquals(2, brought) // old.txt and uploads/a.png
        assertEquals("imported", Files.readString(staging.resolve("shared.txt")))
        assertEquals("old", Files.readString(staging.resolve("old.txt")))
        assertEquals("a", Files.readString(staging.resolve("uploads/a.png")))
        assertEquals("a file now", Files.readString(staging.resolve("conflict")))
        assertFalse(Files.exists(staging.resolve("conflict/inner.txt")))
        assertEquals("the current tree is untouched", "current", Files.readString(volume.resolve("shared.txt")))
    }
}
