package dev.pockethost.core.dataimport

import java.io.IOException
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.security.SecureRandom

/**
 * Replaces a data directory with a prepared one so that, whatever moment the process dies, the
 * directory afterwards holds either the complete old contents or the complete new contents.
 *
 * Every switch is two renames on one filesystem: the current directory moves aside, then the staged
 * one moves into place. Before the first rename an intent file records the three paths. If the
 * process dies between the renames, [recover] (run at startup, before anything can create an empty
 * replacement directory) finishes the switch from the intent file. Leftover staging directories
 * from imports that never reached the switch are deleted by the same pass.
 *
 * All paths live under one project [root]; the work directory is `root/.data-staging`. Paths read
 * back from an intent file are checked to stay inside [root], so a damaged or planted intent file
 * cannot make recovery move or delete anything else.
 */
class DirectorySwap(
    private val root: Path,
    /** Test hook: called after each step; a test throws from it to simulate a crash there. */
    private val afterStep: (Step) -> Unit = {},
) {
    enum class Step { INTENT_WRITTEN, OLD_MOVED_ASIDE, NEW_MOVED_IN }

    val workDir: Path = root.resolve(WORK_DIR)

    /** Creates an empty staging directory, named `<prefix>-<random>`, in the work directory. */
    fun newStagingDir(prefix: String): Path {
        Files.createDirectories(workDir)
        val dir = workDir.resolve("$prefix-${token()}")
        Files.createDirectory(dir)
        return dir
    }

    /**
     * Makes [staged] the new [target]. [staged] must be inside the work directory; [target] must be
     * inside [root] and may not exist yet. The old contents are deleted once the switch is complete.
     */
    fun replace(target: Path, staged: Path) {
        val t = target.toAbsolutePath().normalize()
        val s = staged.toAbsolutePath().normalize()
        require(s.startsWith(workDir.toAbsolutePath().normalize()) && Files.isDirectory(s, LinkOption.NOFOLLOW_LINKS)) { "staged directory must be a directory in the work area" }
        require(t.startsWith(root.toAbsolutePath().normalize()) && t != root.toAbsolutePath().normalize()) { "target must be inside the project" }
        val id = token()
        val old = workDir.resolve("replaced-$id")
        val intent = workDir.resolve("$id$INTENT_SUFFIX")
        writeIntent(intent, t, s, old)
        afterStep(Step.INTENT_WRITTEN)

        val hadTarget = Files.exists(t, LinkOption.NOFOLLOW_LINKS)
        if (hadTarget) {
            try {
                Files.move(t, old, StandardCopyOption.ATOMIC_MOVE)
            } catch (e: IOException) {
                Files.deleteIfExists(intent)
                throw IOException("Could not move the current data aside: ${e.message}", e)
            }
            fsyncDir(t.parent)
            afterStep(Step.OLD_MOVED_ASIDE)
        }
        try {
            Files.createDirectories(t.parent)
            Files.move(s, t, StandardCopyOption.ATOMIC_MOVE)
        } catch (e: IOException) {
            // Put the old data back before reporting the failure.
            if (hadTarget && !Files.exists(t, LinkOption.NOFOLLOW_LINKS)) runCatching { Files.move(old, t, StandardCopyOption.ATOMIC_MOVE) }
            Files.deleteIfExists(intent)
            throw IOException("Could not switch in the new data: ${e.message}", e)
        }
        fsyncDir(t.parent)
        afterStep(Step.NEW_MOVED_IN)
        Files.deleteIfExists(intent)
        fsyncDir(workDir)
        Trees.deleteTree(old)
    }

    /**
     * Finishes or undoes switches interrupted by process death, then deletes unreferenced leftovers
     * in the work directory. Returns a description of each action taken (empty if nothing to do).
     */
    fun recover(): List<String> {
        if (!Files.isDirectory(workDir, LinkOption.NOFOLLOW_LINKS)) return emptyList()
        val actions = mutableListOf<String>()
        val keep = HashSet<Path>()
        val intents = (workDir.toFile().listFiles() ?: emptyArray()).filter { it.name.endsWith(INTENT_SUFFIX) }.map { it.toPath() }
        for (intent in intents) {
            val paths = readIntent(intent)
            if (paths == null) {
                Files.deleteIfExists(intent)
                actions += "Ignored an unreadable data-switch record"
                continue
            }
            val (t, s, o) = paths
            val target = exists(t)
            val staged = exists(s)
            val old = exists(o)
            val name = root.relativize(t).toString()
            when {
                staged && !target && old -> {
                    Files.move(s, t, StandardCopyOption.ATOMIC_MOVE)
                    Trees.deleteTree(o)
                    actions += "Finished an interrupted switch of $name to the new data"
                }
                staged && !target && !old -> {
                    Files.createDirectories(t.parent)
                    Files.move(s, t, StandardCopyOption.ATOMIC_MOVE)
                    actions += "Finished an interrupted switch of $name to the new data"
                }
                staged && target && !old -> {
                    Trees.deleteTree(s)
                    actions += "Discarded an import into $name that was interrupted before it changed anything"
                }
                staged && target && old -> {
                    if (Trees.isEmptyDirectory(t)) {
                        Files.delete(t)
                        Files.move(s, t, StandardCopyOption.ATOMIC_MOVE)
                        Trees.deleteTree(o)
                        actions += "Finished an interrupted switch of $name to the new data"
                    } else {
                        // Never guess with data: keep everything and leave the record for a person.
                        // (.add rather than += : the K2 compiler misresolves += on a mutable
                        // collection of a Java platform type, here Path, to a val reassignment.)
                        keep.add(s)
                        keep.add(o)
                        keep.add(intent)
                        actions += "Found both old and new data for $name after an interruption; kept both in ${root.relativize(workDir)}"
                        continue
                    }
                }
                !staged && target && old -> {
                    Trees.deleteTree(o)
                    actions += "Cleaned up after a completed switch of $name"
                }
                !staged && !target && old -> {
                    Files.createDirectories(t.parent)
                    Files.move(o, t, StandardCopyOption.ATOMIC_MOVE)
                    actions += "Restored the previous data of $name after an interrupted switch"
                }
                else -> Unit // nothing left to do
            }
            Files.deleteIfExists(intent)
        }
        // Anything else in the work area belongs to an import that never reached the switch.
        for (f in workDir.toFile().listFiles() ?: emptyArray()) {
            val p = f.toPath()
            if (p in keep) continue
            Trees.deleteTree(p)
        }
        return actions
    }

    private fun exists(p: Path) = Files.exists(p, LinkOption.NOFOLLOW_LINKS)

    private fun writeIntent(intent: Path, target: Path, staged: Path, old: Path) {
        Files.createDirectories(workDir)
        val base = root.toAbsolutePath().normalize()
        val text = "target=${base.relativize(target)}\nstaged=${base.relativize(staged)}\nold=${base.relativize(old)}\n"
        val tmp = intent.resolveSibling(intent.fileName.toString() + ".tmp")
        FileChannel.open(tmp, StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE).use { ch ->
            ch.write(java.nio.ByteBuffer.wrap(text.toByteArray(Charsets.UTF_8)))
            ch.force(true)
        }
        Files.move(tmp, intent, StandardCopyOption.ATOMIC_MOVE)
        fsyncDir(workDir)
    }

    private fun readIntent(intent: Path): Triple<Path, Path, Path>? = runCatching {
        val values = Files.readAllLines(intent, Charsets.UTF_8).filter { '=' in it }.associate { it.substringBefore('=') to it.substringAfter('=') }
        val base = root.toAbsolutePath().normalize()
        fun resolve(key: String): Path {
            val p = base.resolve(values.getValue(key)).normalize()
            require(p.startsWith(base) && p != base) { "path outside the project" }
            return p
        }
        val target = resolve("target")
        val staged = resolve("staged")
        val old = resolve("old")
        val work = workDir.toAbsolutePath().normalize()
        require(staged.startsWith(work) && old.startsWith(work) && !target.startsWith(work))
        Triple(target, staged, old)
    }.getOrNull()

    /** Best effort: makes renames in [dir] durable across power loss where the platform allows it. */
    private fun fsyncDir(dir: Path?) {
        if (dir == null) return
        runCatching { FileChannel.open(dir, StandardOpenOption.READ).use { it.force(true) } }
    }

    private fun token(): String = ByteArray(6).also { RANDOM.nextBytes(it) }.joinToString("") { "%02x".format(it) }

    companion object {
        const val WORK_DIR = ".data-staging"
        private const val INTENT_SUFFIX = ".swap"
        private val RANDOM = SecureRandom()
    }
}
