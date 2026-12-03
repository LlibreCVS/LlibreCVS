package by.devlab.cvs.branches

import com.intellij.cvsSupport2.cvsoperations.common.CvsAdminSnapshot
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path

/**
 * The mixed count of one working-copy root kept per directory (design decision 9), so that a change re-reads only its
 * directories and a stopped scan resumes where it stopped. Per directory it keeps the number of its files per sticky
 * value, its tracked subdirectories and the membership part of its admin files (listed names, Root, Repository).
 * Not thread-safe: the branch state service uses each model on its scan executor only.
 */
internal class MixedModel(val root: Path) {

    private class Directory(
        val counts: Map<StickyTag.Sticky?, Int>,
        val children: Set<Path>,
        val membership: CvsAdminSnapshot,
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

    /** How many directories the model read since [directoriesRead] was last reset by the caller. */
    var directoriesRead = 0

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
        directories[parentPath] = Directory(parent.counts, parent.children + dir, parent.membership)
    }

    /**
     * Reads the pending and changed directories until the model is [complete]. [onDirectory] is called with each
     * directory before it is read and may throw to stop; the directories not read yet stay for the next run.
     */
    fun run(onDirectory: (Path) -> Unit) {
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
        val snapshot = given ?: CvsAdminSnapshot.read(dir, charsets)
        if (snapshot == null || recheck && dir != root && !stillTracked(dir, snapshot)) {
            remove(dir)
            return
        }
        val counts = HashMap<StickyTag.Sticky?, Int>()
        for (field in StickyTag.fileStickyFields(snapshot)) counts.merge(StickyTag.ofEntry(field), 1, Int::plus)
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
        directories[dir] = Directory(counts, children, membership(snapshot))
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
        if (dir in parent.children) directories[parentPath] = Directory(parent.counts, parent.children - dir, parent.membership)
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
