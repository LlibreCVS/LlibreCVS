package by.devlab.cvs.changeset

import by.devlab.cvs.branches.BranchKind
import by.devlab.cvs.branches.BranchPrompts
import by.devlab.cvs.branches.BranchState
import by.devlab.cvs.branches.BranchSwitcher
import by.devlab.cvs.branches.MixedScan
import by.devlab.cvs.changeset.ChangesetJoins.Direction
import by.devlab.cvs.changeset.ChangesetJoins.Join
import com.intellij.cvsSupport2.changeBrowser.CvsChangeList
import com.intellij.cvsSupport2.connections.CvsRootParser
import com.intellij.openapi.project.Project
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path

/**
 * Merges one committed trunk changeset into the project's CVS working copies, or undoes it there (single-changeset-merge
 * design decisions 3-18): one keyword-safe join per file (`update -kk -j a [-j b]`), each file's previous
 * `CVS/Entries` options put back right after its join; nothing is committed and no tag is moved.
 */
class ChangesetMerger(private val project: Project, private val prompts: BranchPrompts = BranchPrompts.UI) {

    /** One file of a root's plan: its working file, its name in the report (`<root>/<path>`) and its join. */
    data class FileStep(val file: Path, val name: String, val join: Join.Args)

    /**
     * One root of a run: merged with its [files], or skipped for [skip]; [skippedFiles] are the changeset's files of the
     * root that cannot take it (report name → reason).
     */
    data class RootPlan(
        val root: Path,
        val name: String,
        val skip: String?,
        val files: List<FileStep> = emptyList(),
        val skippedFiles: List<Pair<String, String>> = emptyList(),
    )

    /** The plan of [changeset] over [roots] (decisions 7, 8): reads only the working copies' administrative files. */
    fun plan(changeset: CvsChangeList, direction: Direction, roots: List<Path>): List<RootPlan> =
        plan(changeset.fileRevisions, direction, roots)

    /**
     * The plan of the changeset's [revisions] over [roots]: a root is skipped when it is not on the trunk or a branch
     * (also with files on another branch) or holds none of the files; a file is skipped when its folder is not in the
     * working copy or its previous revision is unknown.
     */
    internal fun plan(revisions: List<CvsChangeList.FileRevision>, direction: Direction, roots: List<Path>): List<RootPlan> =
        roots.map { root ->
            val name = BranchSwitcher.rootName(root)
            val module = modulePath(root)
            val own = revisions.mapNotNull { revision -> local(module, revision.path())?.let { revision to it } }
            if (own.isEmpty()) return@map RootPlan(root, name, NO_FILES)
            val state = BranchState.read(root)
            if ((state.kind != BranchKind.TRUNK && state.kind != BranchKind.BRANCH) || MixedScan.count(root) > 0) {
                return@map RootPlan(root, name, NOT_ON_TRUNK_OR_BRANCH)
            }
            val files = ArrayList<FileStep>()
            val skipped = ArrayList<Pair<String, String>>()
            for ((revision, relative) in own) {
                val file = root.resolve(relative)
                val reported = "$name/$relative"
                val folder = file.parent
                if (!Files.isDirectory(folder) || !Files.isDirectory(folder.resolve("CVS"))) {
                    skipped += reported to NO_FOLDER
                    continue
                }
                when (val join = ChangesetJoins.of(revision, direction)) {
                    is Join.Skip -> skipped += reported to join.reason
                    is Join.Args -> files += FileStep(file, reported, join)
                }
            }
            RootPlan(root, name, null, files, skipped)
        }

    /** [path] (relative to the repository root) below the module path [module], or null when it lies elsewhere. */
    private fun local(module: String?, path: String): String? = when {
        module == null -> null
        module.isEmpty() -> path
        path.startsWith("$module/") -> path.substring(module.length + 1)
        else -> null
    }

    companion object {
        const val NOT_ON_TRUNK_OR_BRANCH = "not on the trunk or a branch"
        const val NO_FILES = "has none of the changeset's files"
        const val NO_FOLDER = "its folder is not in the working copy"

        /**
         * The module path of the working copy [root] from its `CVS/Repository` (decision 8): relative as written, or
         * absolute below the repository path of its `CVS/Root` with that prefix stripped; `.` is the repository root.
         * Null when unreadable.
         */
        internal fun modulePath(root: Path): String? {
            val written = try {
                Files.readString(root.resolve("CVS").resolve("Repository")).trim()
            } catch (_: IOException) {
                return null
            }
            val relative = if (written.startsWith("/")) {
                val repository = try {
                    CvsRootParser.valueOf(Files.readString(root.resolve("CVS").resolve("Root")).trim(), false).REPOSITORY
                } catch (_: Exception) {
                    return null
                }?.trimEnd('/') ?: return null
                when {
                    written == repository -> ""
                    written.startsWith("$repository/") -> written.substring(repository.length + 1)
                    else -> return null
                }
            } else {
                written
            }
            return relative.trim('/').let { if (it == ".") "" else it }
        }
    }
}
