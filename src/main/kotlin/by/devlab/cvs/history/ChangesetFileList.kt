package by.devlab.cvs.history

import com.intellij.cvsSupport2.changeBrowser.CvsChangeList.FileRevision
import java.nio.file.Path

/**
 * The text "Copy File List" puts into the clipboard (repository-tags, requirement "Copy File List of a changeset"):
 * the files of the selected changesets whose newest selected revision carries the current week tag, then those that
 * lack it.
 */
object ChangesetFileList {

    /** A CVS working copy of the project: its folder and its module path (`""` for the repository root). */
    data class WorkingCopy(val root: Path, val module: String)

    /**
     * One selected changeset: its [repository] (CVSROOT), its [files], the loaded tags of that repository and how
     * its repository paths are written.
     */
    class Selected(
        val repository: String,
        val files: List<FileRevision>,
        val tags: TagIndex?,
        val display: (String) -> String,
    )

    /** The text of one changeset: [text] of several with [files] as the only selection. */
    fun text(files: List<FileRevision>, tags: TagIndex?, weekTag: String, display: (String) -> String): String =
        text(listOf(Selected("", files, tags, display)), weekTag)

    /**
     * The files of [changesets], each once with its newest revision among them (the latest commit time; on a tie the
     * later one in selection order), except those whose newest revision removed them, written by their changeset's
     * display and sorted as the changed-files tree shows them, in two lists: first those that carry [weekTag] at that
     * revision in their changeset's tags; then, when some lack it, `Not tagged <weekTag>:` and those files, after an
     * empty line when the first list is not empty. A file whose module the tags do not cover (or with no tags) is
     * always in the first list.
     */
    fun text(changesets: List<Selected>, weekTag: String): String {
        val newest = LinkedHashMap<Pair<String, String>, Pair<Selected, FileRevision>>()
        for (changeset in changesets) {
            for (file in changeset.files) {
                val key = changeset.repository to file.path()
                val kept = newest[key]
                if (kept == null || file.time() >= kept.second.time()) newest[key] = changeset to file
            }
        }
        val listed = newest.values.filterNot { (_, file) -> file.removal() }
            .map { (changeset, file) -> Triple(changeset.display(file.path()), changeset.tags, file) }
            .sortedWith(compareBy(TREE_ORDER) { it.first })
        val (notTagged, tagged) = listed.partition { (_, tags, file) ->
            tags != null && tags.covers(file.path()) && weekTag !in tags.tagsOf(file.path(), file.number())
        }
        val first = tagged.joinToString("\n") { it.first }
        if (notTagged.isEmpty()) return first
        val second = "Not tagged $weekTag:\n" + notTagged.joinToString("\n") { it.first }
        return if (tagged.isEmpty()) second else "$first\n\n$second"
    }

    /**
     * How [repositoryPath] is written: inside the working copy of [workingCopies] with the deepest matching module and
     * below [base], its path relative to [base]; otherwise the repository path; both with a leading `/`.
     */
    fun displayPath(repositoryPath: String, workingCopies: List<WorkingCopy>, base: Path?): String {
        val copy = workingCopies
            .filter { it.module.isEmpty() || repositoryPath.startsWith(it.module.trimEnd('/') + "/") }
            .maxByOrNull { it.module.length }
        if (copy != null && base != null) {
            val rest = if (copy.module.isEmpty()) repositoryPath else repositoryPath.substring(copy.module.trimEnd('/').length + 1)
            val local = copy.root.resolve(rest).toAbsolutePath().normalize()
            val home = base.toAbsolutePath().normalize()
            if (local.startsWith(home) && local != home) return "/" + home.relativize(local).joinToString("/")
        }
        return "/" + repositoryPath.trimStart('/')
    }

    /** At each folder level its subfolders first, then its files, each by name ignoring case. */
    private val TREE_ORDER = Comparator<String> { a, b ->
        val left = a.trim('/').split('/')
        val right = b.trim('/').split('/')
        for (i in 0 until minOf(left.size, right.size)) {
            if (left[i] == right[i]) continue
            val leftFolder = i < left.size - 1
            val rightFolder = i < right.size - 1
            if (leftFolder != rightFolder) return@Comparator if (leftFolder) -1 else 1
            val byName = left[i].compareTo(right[i], ignoreCase = true)
            return@Comparator if (byName != 0) byName else left[i].compareTo(right[i])
        }
        left.size - right.size
    }
}
