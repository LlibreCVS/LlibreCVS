package by.devlab.cvs.branches

import com.intellij.cvsSupport2.config.CvsApplicationLevelConfiguration
import com.intellij.cvsSupport2.cvsoperations.common.FindAllRootsHelper
import com.intellij.openapi.application.ApplicationManager
import java.io.IOException
import java.nio.charset.Charset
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
 * only `CVS/Entries`, `CVS/Entries.Log`, `CVS/Tag`, `CVS/Root` and `CVS/Repository` and walks only the
 * subdirectories the working copy tracks, so a nested checkout of its own never marks the outer root.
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
        var files = 0
        var dated = 0
        val pending = ArrayDeque(listOf(root))
        while (pending.isNotEmpty()) {
            val dir = pending.removeFirst()
            onDirectory(dir)
            for (field in StickyTag.fileStickyFields(dir)) {
                val sticky = StickyTag.ofEntry(field)
                if (sticky == rootSticky) continue
                files++
                if (sticky?.date == true) dated++
            }
            pending.addAll(TrackedDirectories.of(dir))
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
     * The sticky field of every file [dir]'s `CVS/Entries` lists, with the additions and removals of its
     * `CVS/Entries.Log` applied. The files are decoded as ISO-8859-1: only the ASCII sticky field is used, and file
     * names written in any encoding keep their bytes (windows-1251 entries, design risks).
     */
    fun fileStickyFields(dir: Path): Collection<String> {
        val files = LinkedHashMap<String, String>()
        for (line in adminLines(dir, "Entries")) {
            if (line.startsWith("/")) entryName(line)?.let { files[it] = stickyField(line) }
        }
        for (line in adminLines(dir, "Entries.Log")) {
            val entry = line.substring(2.coerceAtMost(line.length))
            if (!entry.startsWith("/")) continue
            val name = entryName(entry) ?: continue
            when {
                line.startsWith("A ") -> files[name] = stickyField(entry)
                line.startsWith("R ") -> files.remove(name)
            }
        }
        return files.values
    }

    private fun entryName(line: String): String? = line.split('/').getOrNull(1)?.takeIf { it.isNotEmpty() }

    private fun stickyField(line: String): String = line.split('/').getOrElse(5) { "" }.trim()

    private fun adminLines(dir: Path, name: String): List<String> {
        val file = dir.resolve("CVS").resolve(name)
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) return emptyList()
        return try {
            Files.readString(file, Charsets.ISO_8859_1).split('\n').map { it.removeSuffix("\r") }
        } catch (_: IOException) {
            emptyList()
        }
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
 * (`FindAllRootsHelper.isTrackedChild`): listed as `D/<name>/` in `CVS/Entries` or added in `CVS/Entries.Log`
 * (the last log line wins), a working-copy directory itself, on the same `CVS/Root`, and with a repository path that
 * continues the parent's. Names are matched in each usual CVS encoding (the CVS settings' encoding, UTF-8, the OS
 * encoding), and without regard to case where the file system ignores case.
 */
internal object TrackedDirectories {

    /** The tracked subdirectories of the working-copy directory [dir], sorted by path. */
    fun of(dir: Path): List<Path> {
        if (!isWorkingCopyDirectory(dir)) return emptyList()
        val children = try {
            Files.newDirectoryStream(dir).use { stream ->
                stream.filter { it.fileName.toString() != "CVS" && Files.isDirectory(it, LinkOption.NOFOLLOW_LINKS) }
            }
        } catch (_: IOException) {
            return emptyList()
        }
        if (children.isEmpty()) return emptyList()
        val listed = listedNames(dir)
        return children.filter { tracks(dir, listed, it) }.sortedBy { it.toString() }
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

    /** Whether [dir] is a working-copy directory that its parent does not track: a root of its own. */
    fun isRoot(dir: Path): Boolean {
        if (!isWorkingCopyDirectory(dir)) return false
        val parent = dir.parent ?: return true
        return dir !in of(parent)
    }

    private fun listedNames(dir: Path): Set<String> {
        val entries = try {
            FindAllRootsHelper.readEntries(dir)
        } catch (_: IOException) {
            ByteArray(0)
        }
        val log = bytes(dir.resolve("CVS/Entries.Log"))
        val names = HashSet<String>()
        for (charset in adminFileCharsets()) {
            val listed = LinkedHashSet<String>()
            for (line in lines(entries, charset)) directoryName(line)?.let { listed += it }
            for (line in lines(log, charset)) {
                val name = directoryName(line.substring(2.coerceAtMost(line.length))) ?: continue
                if (line.startsWith("A ")) listed += name
                if (line.startsWith("R ")) listed -= name
            }
            names += listed
        }
        return names
    }

    /**
     * Whether [parent], listing the directory names [listed], tracks [child]. Where the file system ignores case, a
     * name and a repository path that differ from the parent's only in case also match (a repository can hold `TIN`
     * and `tin`, which share one directory there); this is probed only when the exact comparison fails.
     */
    private fun tracks(parent: Path, listed: Set<String>, child: Path): Boolean {
        val name = child.fileName.toString()
        if (name in listed && continuesParent(parent, child, ignoreCase = false)) return true
        return listed.any { it.equals(name, ignoreCase = true) } &&
            FindAllRootsHelper.resolvesRegardlessOfCase(child) &&
            continuesParent(parent, child, ignoreCase = true)
    }

    private fun continuesParent(parent: Path, child: Path, ignoreCase: Boolean): Boolean {
        if (!isWorkingCopyDirectory(child)) return false
        return try {
            val parentRoot = Files.readString(parent.resolve("CVS/Root"), Charsets.ISO_8859_1).trim()
            val childRoot = Files.readString(child.resolve("CVS/Root"), Charsets.ISO_8859_1).trim()
            if (parentRoot != childRoot) return false
            val parentRepository = bytes(parent.resolve("CVS/Repository"))
            val childRepository = bytes(child.resolve("CVS/Repository"))
            val name = child.fileName.toString()
            adminFileCharsets().any { charset ->
                String(childRepository, charset).trim()
                    .equals(String(parentRepository, charset).trim().trimEnd('/') + "/" + name, ignoreCase)
            }
        } catch (_: IOException) {
            false
        }
    }

    private fun directoryName(line: String): String? {
        if (!line.startsWith("D/")) return null
        return line.substring(2).substringBefore('/').takeIf { it.isNotEmpty() }
    }

    private fun lines(bytes: ByteArray, charset: Charset): List<String> = String(bytes, charset).split(Regex("\r?\n"))

    /** [file]'s bytes; none when it is missing or cannot be read (another process may hold it while rewriting it). */
    private fun bytes(file: Path): ByteArray {
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) return ByteArray(0)
        return try {
            Files.readAllBytes(file)
        } catch (_: IOException) {
            ByteArray(0)
        }
    }

    private fun adminFileCharsets(): Set<Charset> {
        val charsets = LinkedHashSet<Charset>()
        if (ApplicationManager.getApplication() != null) {
            val configured = CvsApplicationLevelConfiguration.getInstance().ENCODING
            if (configured != CvsApplicationLevelConfiguration.DEFAULT && Charset.isSupported(configured)) {
                charsets += Charset.forName(configured)
            }
        }
        charsets += Charsets.UTF_8
        System.getProperty("native.encoding")?.takeIf { Charset.isSupported(it) }?.let { charsets += Charset.forName(it) }
        return charsets
    }
}
