package by.devlab.cvs.branches

import com.intellij.cvsSupport2.cvsoperations.common.CvsAdminSnapshot
import com.intellij.cvsSupport2.cvsoperations.common.FindAllRootsHelper
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeParseException

/** What a CVS working-copy root is on, as its root directory's `CVS/Tag` records it (design decision 6). */
enum class BranchKind { TRUNK, BRANCH, TAG, DATE }

/**
 * The state of one CVS working-copy root: the trunk, a branch, a plain tag or a date. [name] is the branch or tag
 * name, or the date as the indicator shows it (in the IDE's time zone); it is empty on the trunk. [utc] is a date as
 * `CVS/Tag` records it, in UTC (`yyyy-MM-dd HH:mm:ss`), or null when it is not a readable date.
 */
data class BranchState(val kind: BranchKind, val name: String, val utc: String? = null) {

    /** The indicator's text: `trunk`, the branch name, `<tag> (tag)` or `<date> (date)`. */
    val text: String
        get() = when (kind) {
            BranchKind.TRUNK -> "trunk"
            BranchKind.BRANCH -> name
            BranchKind.TAG -> "$name (tag)"
            BranchKind.DATE -> "$name (date)"
        }

    /** The tooltip line for this state; on a tag or a date it says that a commit is not possible there. */
    val tooltip: String
        get() = when (kind) {
            BranchKind.TRUNK -> "On the trunk"
            BranchKind.BRANCH -> "On branch $name"
            BranchKind.TAG -> "On tag $name: a commit is not possible on a tag"
            BranchKind.DATE -> "On date $name${utc?.let { " ($it UTC)" }.orEmpty()}: a commit is not possible on a date"
        }

    companion object {
        val TRUNK = BranchState(BranchKind.TRUNK, "")

        /** Reads the state of the working-copy root [root] from its `CVS/Tag`. Reads only that file. */
        fun read(root: Path): BranchState = parse(StickyTag.readDirectoryTag(root))

        /** The state a `CVS/Tag` line records (`T<branch>`, `N<tag>`, `D<date>`); null or empty is the trunk. */
        fun parse(tagLine: String?): BranchState {
            val line = tagLine?.trim().orEmpty()
            if (line.length < 2) return TRUNK
            val value = line.substring(1)
            return when (line[0]) {
                'T' -> BranchState(BranchKind.BRANCH, value)
                'N' -> BranchState(BranchKind.TAG, value)
                'D' -> date(value)
                else -> TRUNK
            }
        }

        private val RECORDED: DateTimeFormatter = DateTimeFormatter.ofPattern("uuuu.MM.dd.HH.mm.ss")
        private val SHOWN: DateTimeFormatter = DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm:ss")

        /**
         * A date `CVS/Tag` records in UTC (`2026.11.01.12.00.00`) shown as `yyyy-MM-dd HH:mm:ss` in the IDE's default
         * time zone, with the UTC value kept for the tooltip (design decision 14); anything else as it is recorded.
         */
        private fun date(value: String): BranchState {
            val instant = try {
                LocalDateTime.parse(value, RECORDED).toInstant(ZoneOffset.UTC)
            } catch (_: DateTimeParseException) {
                return BranchState(BranchKind.DATE, value)
            }
            return BranchState(
                BranchKind.DATE,
                SHOWN.withZone(ZoneId.systemDefault()).format(instant),
                SHOWN.withZone(ZoneOffset.UTC).format(instant),
            )
        }
    }
}

/**
 * A root's [state] with the number of its files whose sticky tag differs from the root's ([mixedFiles], design
 * decision 7), of which [datedFiles] are on a sticky date; the ` *` mark and the tooltip's counts come from them.
 */
data class RootStatus(val state: BranchState, val mixedFiles: Int = 0, val datedFiles: Int = 0) {

    /** The state's text, followed by ` *` when files are on another branch or a date. */
    val text: String get() = if (mixedFiles > 0) "${state.text} *" else state.text

    /** The state's tooltip line, with the number of files on another branch and on a date when there are any. */
    val tooltip: String
        get() = buildList {
            add(state.tooltip)
            files(mixedFiles - datedFiles, "on another branch")?.let(::add)
            files(datedFiles, if (state.kind == BranchKind.DATE) "on another date" else "on a date")?.let(::add)
        }.joinToString("; ")

    private fun files(count: Int, where: String): String? = when {
        count == 1 -> "1 file is $where"
        count > 1 -> "$count files are $where"
        else -> null
    }

    companion object {
        /** The status of a root in [state] whose scan found [mixed]. */
        fun of(state: BranchState, mixed: MixedCount): RootStatus = RootStatus(state, mixed.files, mixed.dated)
    }
}

/** What [MixedScan] found: the [files] whose sticky tag differs from the root's, of which [dated] are on a date. */
data class MixedCount(val files: Int, val dated: Int)

/**
 * Counts the files of a working copy whose sticky tag differs from its root's (design decisions 7, 15, 18). It reads
 * only `CVS/Entries`, `CVS/Entries.Log`, `CVS/Tag`, `CVS/Root` and `CVS/Repository`, each of each directory at most
 * once, and walks only the subdirectories the working copy tracks, so a nested checkout of its own never marks the
 * outer root.
 */
object MixedScan {

    /**
     * The number of files of the working copy [root] on another branch than the root directory; [onDirectory] is
     * called with each working-copy directory scanned.
     */
    fun count(root: Path, onDirectory: (Path) -> Unit = {}): Int = scan(root, onDirectory).files

    /**
     * The files of the working copy [root] whose sticky tag differs from the root directory's, with those on a sticky
     * date counted apart; [onDirectory] is called with each working-copy directory scanned.
     */
    fun scan(root: Path, onDirectory: (Path) -> Unit = {}): MixedCount {
        val rootSticky = StickyTag.ofDirectoryTag(StickyTag.readDirectoryTag(root))
        val charsets = CvsAdminSnapshot.AdminCharsets.current()
        var files = 0
        var dated = 0
        val pending = ArrayDeque(listOf(root to CvsAdminSnapshot.read(root, charsets)))
        while (pending.isNotEmpty()) {
            val (dir, snapshot) = pending.removeFirst()
            onDirectory(dir)
            if (snapshot == null) continue
            for (field in StickyTag.fileStickyFields(snapshot)) {
                val sticky = StickyTag.ofEntry(field)
                if (sticky == rootSticky) continue
                files++
                if (sticky?.date == true) dated++
            }
            pending.addAll(TrackedDirectories.of(dir, snapshot))
        }
        return MixedCount(files, dated)
    }
}

/** Reading the sticky information CVS keeps in a directory's administrative files. */
internal object StickyTag {

    /** A sticky tag or date without its one-letter prefix; null stands for the trunk (no sticky information). */
    data class Sticky(val date: Boolean, val value: String)

    /** The sticky information of a directory's `CVS/Tag` line: `T`/`N` name or `D` date (decision 18). */
    fun ofDirectoryTag(line: String?): Sticky? {
        val tag = line?.trim().orEmpty()
        if (tag.length < 2) return null
        return when (tag[0]) {
            'T', 'N' -> Sticky(false, tag.substring(1))
            'D' -> Sticky(true, tag.substring(1))
            else -> null
        }
    }

    /** The sticky information of a `CVS/Entries` sticky field: `T` name (branch, tag or revision) or `D` date. */
    fun ofEntry(field: String): Sticky? {
        if (field.length < 2) return null
        return when (field[0]) {
            'T' -> Sticky(false, field.substring(1))
            'D' -> Sticky(true, field.substring(1))
            else -> null
        }
    }

    /**
     * The sticky field of every file the directory of [snapshot] lists in `CVS/Entries`, with the additions and
     * removals of its `CVS/Entries.Log` applied (`CvsAdminSnapshot.fileStickyFields`); none when they cannot be read.
     */
    fun fileStickyFields(snapshot: CvsAdminSnapshot): List<String> =
        try {
            snapshot.fileStickyFields()
        } catch (_: IOException) {
            emptyList()
        }

    /** The first line of [dir]'s `CVS/Tag`, or null when there is none or it cannot be read. */
    fun readDirectoryTag(dir: Path): String? {
        val file = dir.resolve("CVS").resolve("Tag")
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) return null
        return try {
            // Tag names and dates are ASCII; ISO-8859-1 never fails to decode.
            Files.readString(file, Charsets.ISO_8859_1).lineSequence().firstOrNull()
        } catch (_: IOException) {
            null
        }
    }
}

/**
 * The subdirectories a working-copy directory tracks, found the way working-copy detection finds them
 * (`CvsAdminSnapshot.tracks`): listed as `D/<name>/` in `CVS/Entries` or added in `CVS/Entries.Log` (the last log line
 * wins), a working-copy directory itself, on the same `CVS/Root`, and with a repository path that continues the
 * parent's. Names are matched in each usual CVS encoding (the CVS settings' encoding, UTF-8, the OS encoding), and
 * without regard to case where the file system ignores case.
 */
internal object TrackedDirectories {

    /** The tracked subdirectories of the working-copy directory [dir], sorted by path. */
    fun of(dir: Path): List<Path> {
        val snapshot = CvsAdminSnapshot.read(dir, CvsAdminSnapshot.AdminCharsets.current()) ?: return emptyList()
        return of(dir, snapshot).map { it.first }
    }

    /**
     * The tracked subdirectories of the working-copy directory [dir] whose admin files [snapshot] holds, sorted by
     * path, each with its own snapshot (read with the same encodings). A subdirectory whose admin files cannot be read
     * is not tracked; none are when [dir]'s entries cannot be read.
     */
    fun of(dir: Path, snapshot: CvsAdminSnapshot): List<Pair<Path, CvsAdminSnapshot>> {
        val children = try {
            Files.newDirectoryStream(dir).use { stream ->
                stream.filter { it.fileName.toString() != "CVS" && Files.isDirectory(it, LinkOption.NOFOLLOW_LINKS) }
            }
        } catch (_: IOException) {
            return emptyList()
        }
        if (children.isEmpty()) return emptyList()
        val listed = try {
            snapshot.listedNames()
        } catch (_: IOException) {
            return emptyList()
        }
        return children.sortedBy { it.toString() }.mapNotNull { child -> tracked(listed, snapshot, child) }
    }

    /**
     * [child] with its snapshot when the directory of [parent], listing the directory names [listed], tracks it. The
     * child's admin files are read only when its name is listed (in any case).
     */
    fun tracked(listed: Set<String>, parent: CvsAdminSnapshot, child: Path): Pair<Path, CvsAdminSnapshot>? {
        val name = child.fileName.toString()
        if (listed.none { it.equals(name, ignoreCase = true) }) return null
        val snapshot = CvsAdminSnapshot.read(child, parent.charsets) ?: return null
        return try {
            if (parent.tracks(child, snapshot)) child to snapshot else null
        } catch (_: IOException) {
            null
        }
    }

    /**
     * Whether [dir] has the administrative files of a CVS working-copy directory; a CVS/Entries being replaced by
     * CVS/Entries~ counts as present (`FindAllRootsHelper.entriesFile`).
     */
    fun isWorkingCopyDirectory(dir: Path): Boolean {
        val admin = dir.resolve("CVS")
        return FindAllRootsHelper.entriesFile(dir) != null &&
            listOf("Root", "Repository").all { Files.isRegularFile(admin.resolve(it), LinkOption.NOFOLLOW_LINKS) }
    }
}
