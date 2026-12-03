package by.devlab.cvs.branches

import com.intellij.cvsSupport2.cvsoperations.common.CvsAdminSnapshot
import com.intellij.cvsSupport2.cvsoperations.common.FindAllRootsHelper
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes

/**
 * The mixed count of one working-copy root kept per directory (design decision 9), so that a change re-reads only its
 * directories and a stopped scan resumes where it stopped. Per directory it keeps the number of its files per sticky
 * value, its tracked subdirectories and the membership part of its admin files (listed names, Root, Repository).
 * Not thread-safe: the branch state service uses each model on its scan executor only.
 */
internal class MixedModel(val root: Path) {

    /**
     * One directory as last read: its file counts per sticky value, its tracked subdirectories, the membership part of
     * its admin files, and the [stamp] of its CVS/Entries and CVS/Entries.Log taken before they were read.
     */
    private data class Directory(
        val counts: Map<StickyTag.Sticky?, Int>,
        val children: Set<Path>,
        val membership: CvsAdminSnapshot,
        val stamp: List<Any>,
    )

    private var charsets = CvsAdminSnapshot.AdminCharsets.current()

    /** The directories read, by path. */
    private val directories = HashMap<Path, Directory>()

    /**
     * Directories pending their first read, in walk order, each with its snapshot when its parent already read its
     * Root and Repository (null for the root).
     */
    private val pending = LinkedHashMap<Path, CvsAdminSnapshot?>()

    /** Directories of the model whose admin files changed since they were read. */
    private val dirty = LinkedHashSet<Path>()

    /** How many directories the model read, and in how many nanoseconds, since the caller last reset them. */
    var directoriesRead = 0
    var readNanos = 0L

    /** Whether the model has been reading the whole working copy since [reset], until the caller clears it. */
    var fullRun = false

    init {
        reset()
    }

    /** Whether every directory is read and none changed since: the count is the full scan's. */
    val complete: Boolean get() = pending.isEmpty() && dirty.isEmpty()

    /** Forgets every directory, so that the next [run] reads the whole working copy again. */
    fun reset() {
        charsets = CvsAdminSnapshot.AdminCharsets.current()
        directories.clear()
        pending.clear()
        dirty.clear()
        pending[root] = null
        fullRun = true
    }

    /**
     * Notes that the admin files of [dir] changed. A directory of the model is read again by the next [run]; one still
     * pending is read once anyway; one outside the model is checked against its parent's listed names when its parent
     * is in the model, and otherwise ignored (it is reached through its parent's change).
     */
    fun markDirty(dir: Path) {
        if (!dir.startsWith(root) || dir in pending) return
        if (dir in directories) {
            dirty.add(dir)
            return
        }
        val parentPath = dir.parent ?: return
        val parent = directories[parentPath] ?: return
        val listed = listedNames(parent.membership) ?: return
        val (_, snapshot) = TrackedDirectories.tracked(listed, parent.membership, dir) ?: return
        pending[dir] = snapshot
        directories[parentPath] = parent.copy(children = parent.children + dir)
    }

    /**
     * Reads the pending and changed directories until the model is [complete]. [onDirectory] is called with each
     * directory before it is read and may throw to stop; the directories not read yet stay for the next run.
     */
    fun run(onDirectory: (Path) -> Unit) {
        val started = System.nanoTime()
        try {
            runUntilComplete(onDirectory)
        } finally {
            readNanos += System.nanoTime() - started
        }
    }

    private fun runUntilComplete(onDirectory: (Path) -> Unit) {
        while (true) {
            val changed = dirty.firstOrNull()
            if (changed != null) {
                onDirectory(changed)
                dirty.remove(changed)
                if (changed in directories) read(changed, null, recheck = true)
                continue
            }
            val next = pending.entries.firstOrNull() ?: return
            onDirectory(next.key)
            pending.remove(next.key)
            read(next.key, next.value, recheck = false)
        }
    }

    /**
     * Marks dirty every directory whose CVS/Entries or CVS/Entries.Log differs in size or modification time from when
     * it was read (design decision 17), so that the next [run] reads them again even when the IDE missed the change.
     * Reads only file attributes.
     */
    fun verify() {
        for ((dir, directory) in directories) {
            if (entriesStamp(dir) != directory.stamp) dirty.add(dir)
        }
    }

    /** The files whose sticky tag differs from [rootSticky], the root directory's, with those on a date counted apart. */
    fun count(rootSticky: StickyTag.Sticky?): MixedCount {
        var files = 0
        var dated = 0
        for (directory in directories.values) {
            for ((sticky, count) in directory.counts) {
                if (sticky == rootSticky) continue
                files += count
                if (sticky?.date == true) dated += count
            }
        }
        return MixedCount(files, dated)
    }

    /**
     * Reads [dir] (with [given], its snapshot whose Root and Repository its parent read, if any): its counts and
     * tracked subdirectories replace what the model held. With [recheck], a changed directory, it is also checked
     * against its parent's kept admin data, since its own Root or Repository may have changed.
     */
    private fun read(dir: Path, given: CvsAdminSnapshot?, recheck: Boolean) {
        directoriesRead++
        val stamp = entriesStamp(dir)
        val snapshot = given ?: CvsAdminSnapshot.read(dir, charsets)
        if (snapshot == null || recheck && dir != root && !stillTracked(dir, snapshot)) {
            remove(dir)
            return
        }
        val fields = try {
            snapshot.fileStickyFields()
        } catch (_: IOException) {
            // The entries cannot be read now (cvs may be rewriting them): the directory keeps what the model had, and
            // its unknown stamp makes verification read it again.
            directories[dir] = directories[dir]?.copy(stamp = UNREAD) ?: Directory(emptyMap(), emptySet(), snapshot, UNREAD)
            return
        }
        val counts = HashMap<StickyTag.Sticky?, Int>()
        for (field in fields) counts.merge(StickyTag.ofEntry(field), 1, Int::plus)
        val before = directories[dir]?.children.orEmpty()
        val children = LinkedHashSet<Path>()
        val listed = listedNames(snapshot)
        if (listed != null) {
            for (child in subdirectories(dir)) {
                val known = directories[child]?.membership
                    ?: if (child in pending) pending[child] else null
                val tracked = when {
                    listed.none { it.equals(child.fileName.toString(), ignoreCase = true) } -> false
                    // Kept or pending data of the child: its admin files are not read again.
                    known != null -> tracks(snapshot, child, known)
                    child in pending -> true
                    else -> TrackedDirectories.tracked(listed, snapshot, child)?.also { pending[child] = it.second } != null
                }
                if (tracked) children.add(child)
            }
        }
        for (gone in before - children) remove(gone)
        pending.keys.filter { it.parent == dir && it !in children }.forEach { remove(it) }
        directories[dir] = Directory(counts, children, membership(snapshot), stamp)
    }

    /** Whether [dir], with its new [snapshot], is still tracked by its parent's kept admin data. */
    private fun stillTracked(dir: Path, snapshot: CvsAdminSnapshot): Boolean {
        val parent = directories[dir.parent] ?: return false
        val listed = listedNames(parent.membership) ?: return false
        return listed.any { it.equals(dir.fileName.toString(), ignoreCase = true) } && tracks(parent.membership, dir, snapshot)
    }

    private fun tracks(parent: CvsAdminSnapshot, child: Path, snapshot: CvsAdminSnapshot): Boolean =
        try {
            parent.tracks(child, snapshot)
        } catch (_: IOException) {
            false
        }

    /** Drops [dir] and every directory below it from the model and from the work set. */
    private fun remove(dir: Path) {
        directories.keys.removeIf { it.startsWith(dir) }
        pending.keys.removeIf { it.startsWith(dir) }
        dirty.removeIf { it.startsWith(dir) }
        val parentPath = dir.parent ?: return
        val parent = directories[parentPath] ?: return
        if (dir in parent.children) directories[parentPath] = parent.copy(children = parent.children - dir)
    }

    private fun listedNames(snapshot: CvsAdminSnapshot): Set<String>? =
        try {
            snapshot.listedNames()
        } catch (_: IOException) {
            null
        }

    /** The part of [snapshot] its subdirectories are checked against; an unreadable one tracks nothing. */
    private fun membership(snapshot: CvsAdminSnapshot): CvsAdminSnapshot =
        try {
            snapshot.membershipOnly()
        } catch (_: IOException) {
            snapshot
        }

    /**
     * The name, size and modification time of [dir]'s entries file (CVS/Entries, or CVS/Entries~ while it is replaced)
     * and of its CVS/Entries.Log; `absent` for a missing one.
     */
    private fun entriesStamp(dir: Path): List<Any> {
        val admin = dir.resolve("CVS")
        val entries = FindAllRootsHelper.entriesFile(dir) ?: admin.resolve("Entries")
        return listOf(entries, admin.resolve("Entries.Log")).flatMap { file ->
            try {
                val attributes = Files.readAttributes(file, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
                listOf(file.fileName.toString(), attributes.size(), attributes.lastModifiedTime())
            } catch (_: IOException) {
                listOf(file.fileName.toString(), "absent")
            }
        }
    }

    private companion object {
        /** The stamp of a directory whose entries could not be read: it equals no stamp read from disk. */
        val UNREAD: List<Any> = listOf("unread")
    }

    /** The subdirectories of [dir] on disk except `CVS`, sorted by path; none when it cannot be listed. */
    private fun subdirectories(dir: Path): List<Path> =
        try {
            Files.newDirectoryStream(dir).use { stream ->
                stream.filter { it.fileName.toString() != "CVS" && Files.isDirectory(it, LinkOption.NOFOLLOW_LINKS) }
            }.sortedBy { it.toString() }
        } catch (_: IOException) {
            emptyList()
        }
}
