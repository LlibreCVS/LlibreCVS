package by.devlab.cvs.branches

import by.devlab.cvs.branches.MergeService.Companion.TRUNK
import by.devlab.cvs.branches.MergeService.UnfinishedMerge
import by.devlab.cvs.changeset.ChangesetMerger
import by.devlab.cvs.changeset.KeywordOptions
import com.intellij.cvsSupport2.CvsUtil
import com.intellij.cvsSupport2.actions.update.UpdateSettings
import com.intellij.cvsSupport2.config.CvsConfiguration
import com.intellij.cvsSupport2.cvshandlers.CommandCvsHandler
import com.intellij.cvsSupport2.cvshandlers.CvsUpdatePolicy
import com.intellij.cvsSupport2.cvsoperations.dateOrRevision.RevisionOrDate
import com.intellij.cvsSupport2.updateinfo.UpdatedFilesProcessor
import com.intellij.openapi.diagnostic.ControlFlowException
import com.intellij.openapi.progress.ProcessCanceledException
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.vcs.FilePath
import com.intellij.openapi.vcs.update.FileGroup
import com.intellij.openapi.vcs.update.UpdatedFiles
import com.intellij.vcsUtil.VcsUtil
import org.netbeans.lib.cvsclient.admin.Entry
import org.netbeans.lib.cvsclient.command.KeywordSubstitution
import java.nio.file.Files
import java.nio.file.InvalidPathException
import java.nio.file.Path

/**
 * Merges a branch or the trunk into what each root is on now, with merge-point tags (cvs-branch-merge decisions 3, 4,
 * 5, 11, 13, 14, 16): plans each root (merged, or skipped with the reason), then per root moves the snapshot tag
 * `<SRC>_MERGING_<DST>` to the source, checks whether `<SRC>_MERGED_<DST>` exists, runs `update -kk -j … [-j …]` and
 * records the unfinished merge. A failure in one root does not stop the others; nothing is committed or rolled back.
 */
class BranchMerger(private val project: Project, private val prompts: BranchPrompts = BranchPrompts.UI) {

    /** One root of a merge: merged into [target] (`TRUNK` or a branch name), or skipped for [skip]. */
    data class Step(val root: Path, val name: String, val target: String?, val skip: String?)

    /**
     * Each root of [roots] merged or skipped (decision 11): skipped when the source is a branch named `TRUNK`, when the
     * root's list lacks the source, when it is on a tag or a date or has files on another branch, when it is on the
     * source itself or when it has an unfinished merge. Reads only the working copy and the remembered state.
     */
    fun plan(source: SwitchTarget, roots: List<Path>): List<Step> {
        val lists = BranchListService.getInstance(project)
        val merges = MergeService.getInstance(project)
        return roots.map { root ->
            val name = BranchSwitcher.rootName(root)
            val state = BranchState.read(root)
            val target = when (state.kind) {
                BranchKind.TRUNK -> TRUNK
                BranchKind.BRANCH -> state.name
                else -> null
            }
            val skip = when {
                source is SwitchTarget.Branch && source.name == TRUNK -> "a branch named $TRUNK cannot be merged"
                source is SwitchTarget.Branch && lists.list(root)?.branches?.contains(source.name) != true ->
                    "lacks the branch ${source.name}"
                target == null || BranchStateService.getInstance(project).mixedFiles(root) > 0 -> "not on the trunk or a branch"
                target == sourceName(source) -> "already on ${source.text}"
                else -> merges.unfinished(root)?.let { "$UNFINISHED_MERGE ${it.source}" }
            }
            Step(root, name, target, skip)
        }
    }

    /** Merges [source] into [roots] on the calling thread (never the UI thread), shows the report and returns it. */
    fun merge(source: SwitchTarget, roots: List<Path>): BranchReport? {
        val steps = plan(source, roots)
        // Uncommitted changes are confirmed before anything, even the snapshot tag, happens (decision 6).
        val active = steps.filter { it.skip == null }
        val snapshot = LocalChanges.read(project, active.map { it.root })
        val changes = active.filter { snapshot.files[it.root].orEmpty().isNotEmpty() }
            .associate { it.name to snapshot.files[it.root].orEmpty().size }
        // A change list still updating may not show every change: then the user is asked all the same (local-changes-check).
        val incomplete = active.isNotEmpty() && !snapshot.complete
        // After a cancel during the preparation nothing is asked: the loop ends in the cancel report (decision 16).
        if ((changes.isNotEmpty() || incomplete) && !isCancelled() && !prompts.confirmMerge(project, source.text, changes, incomplete)) return null
        val notes = ArrayList<String>()
        val merged = ArrayList<String>()
        var conflicts = Conflicts()
        val failed = ArrayList<Pair<String, String>>()
        // A cancel ends the loop in the report (cancellable-branch-operations decisions 5, 7, 9): the root it interrupted
        // is cancelled, the roots not reached are skipped.
        val reached = HashSet<Step>()
        val cancelled = ArrayList<Pair<String, String>>()
        var wasCancelled = false
        var current: Step? = null
        try {
            for (step in steps.filter { it.skip == null }) {
                ProgressManager.checkCanceled()
                current = step
                reached += step
                val result = mergeRoot(step.root, source, step.target!!, snapshot.files[step.root].orEmpty())
                current = null
                failed += result.inTheWay.map { file -> "${step.name}/$file" to ChangesetMerger.inTheWay(file.substringAfterLast('/')) }
                if (result.incomplete) notes += "$STILL_UPDATING_NOTE ${step.name} may lack files."
                notes += result.compressed
                if (result.error != null) {
                    failed += step.name to result.error
                    continue
                }
                merged += step.name
                conflicts += result.conflicts
            }
        } catch (_: ProcessCanceledException) {
            wasCancelled = true
            current?.let { step ->
                // The root had no unfinished merge before (plan), so one now holds what the cancelled update merged.
                cancelled += step.name to if (MergeService.getInstance(project).unfinished(step.root) != null) PARTLY_MERGED else NOTHING_MERGED
            }
        }
        val skipped = steps.mapNotNull { step ->
            (step.skip ?: BranchReport.CANCELLED.takeIf { wasCancelled && step !in reached })?.let { step.name to it }
        }
        val report = BranchReport(
            "Merge ${source.text} into current", merged, skipped, conflicts.names, failed, switchedLabel = "Merged", notes = notes,
            conflictFiles = conflicts.files, binaryConflictFiles = conflicts.binary, cancelled = cancelled, replaced = conflicts.replaced,
        )
        CvsRunner.notify(project, report)
        return report
    }

    /** Merges in a background task as the project's branch operation (decision 11). */
    fun start(source: SwitchTarget, roots: List<Path>) {
        BranchOperations.getInstance(project).queue("Merging ${source.text}", cancellable = true) { merge(source, roots) }
    }

    /**
     * What merging one root did: the CVS [error], or null, the files left with [conflicts], the files (below the root)
     * not merged because an unversioned local file is [inTheWay], and whether the change list was still updating when
     * the merged files were recorded ([incomplete], local-changes-check), and the report notes of the untouched files
     * whose keywords could not be expanded again ([compressed], branch-merge-kk-scope).
     */
    private data class RootResult(
        val error: String?,
        val conflicts: Conflicts = Conflicts(),
        val inTheWay: List<String> = emptyList(),
        val incomplete: Boolean = false,
        val compressed: List<String> = emptyList(),
    )

    /**
     * Merges [source] into [root], on [target]; [modified] are the root's files with local changes before the merge.
     * The files the merge did not change get their keyword options back (branch-merge-kk-scope).
     */
    private fun mergeRoot(root: Path, source: SwitchTarget, target: String, modified: List<Path>): RootResult {
        val src = sourceName(source)
        val merging = MergeService.tagName(src, "MERGING", target)
        val merged = MergeService.tagName(src, "MERGED", target)
        try {
            // The snapshot first (decision 3): it marks exactly what this merge brings, even if the source moves on.
            CvsTags.move(project, root, if (source is SwitchTarget.Branch) source.name else "HEAD", merging)
                ?.let { return RootResult(it) }
            // One log tells whether the root was merged before and which revisions the snapshot marks (decisions 11, 14).
            val tags = CvsTags.revisions(project, root, setOf(merging, merged))
            val snapshot = tags[merging].orEmpty()
            // Without MERGED, `-j A -j B` would treat every file as added between A and B: one -j from the branch point.
            val from = if (tags[merged].orEmpty().isNotEmpty()) merged else null
            val record = UnfinishedMerge(src, target, emptyMap(), snapshot)
            // Without the groups a binary (-kb) file reaches a null group in UpdatedFilesProcessor.
            val updated = UpdatedFiles.create().also { CvsUpdatePolicy.fillGroups(it) }
            // Read before the update: `update -kk` makes every entry of the root -kk, also of the files it does not change.
            val options = KeywordOptions.snapshot(root)
            var rewritten = emptyList<Path>()
            val update = try {
                update(root, from, merging, snapshot.keys, updated)
            } catch (e: ProcessCanceledException) {
                // A cancelled update may have merged part of the files: they are tracked like after a failed one
                // (cancellable-branch-operations decision 7), then the cancel ends the merge.
                try {
                    recordChanged(root, record, updated)
                } catch (x: Exception) {
                    // A failed record must not turn the cancel into the root's failure.
                    if (x is ControlFlowException) throw x
                    e.addSuppressed(x)
                }
                throw e
            } finally {
                // Also after a failure or a cancel (branch-merge-kk-scope).
                rewritten = restoreUntouched(root, options, updated, modified)
            }
            // Also after a failed update, which may have merged part of the files: they are tracked all the same.
            val complete = recordChanged(root, record, updated)
            // Not after a cancel: the fetch is a CVS command of its own.
            val problems = KeywordOptions.reexpand(project, rewritten)
            val compressed = problems.map { (file, problem) -> "${BranchSwitcher.rootName(root)}/${relative(root, file)}: $problem" }
            return update.copy(incomplete = !complete, compressed = compressed)
        } catch (e: Exception) {
            // A cancel or another control-flow exception ends the operation; it is not a root's failure.
            if (e is ControlFlowException) throw e
            return RootResult(e.message ?: e.toString())
        }
    }

    /**
     * Records [merge] as [root]'s unfinished merge with every file the change list shows as changed in the root now, and
     * every file [updated] reports as merged, merged with conflicts or created, which a change list still updating may
     * not show yet (local-changes-check), each with its `CVS/Entries` revision (decision 13); nothing when no file
     * changed. Returns whether the change list had taken in the root.
     */
    private fun recordChanged(root: Path, merge: UnfinishedMerge, updated: UpdatedFiles): Boolean {
        // The update already reloaded what it touched, or the whole root after a failure or a cancel.
        val snapshot = LocalChanges.read(project, listOf(root), reload = false)
        val reported = MERGED_GROUPS.flatMap { updated.getGroupById(it)?.files.orEmpty() }.mapNotNull(::absolute)
        val changed = (snapshot.files[root].orEmpty() + reported).distinct()
        val files = changed.mapNotNull { file -> relative(root, file)?.let { it to entryRevision(file).orEmpty() } }.toMap()
        if (files.isNotEmpty()) MergeService.getInstance(project).record(root, merge.copy(files = files))
        return snapshot.complete
    }

    /**
     * Puts back the keyword options [before] held (read before the update) for every file of [root] the merge did not
     * change: not reported by [updated] as merged, merged with conflicts or created, and with the same revision and no
     * merge, conflict, added or removed mark in its entry now; a `-kb` entry is never touched. Returns those of them,
     * without local changes before the merge ([modified]), whose entry the update rewrote: their working file may hold
     * compressed keywords.
     */
    private fun restoreUntouched(root: Path, before: Map<Path, Entry>, updated: UpdatedFiles, modified: List<Path>): List<Path> {
        val merged = MERGED_GROUPS.flatMap { updated.getGroupById(it)?.files.orEmpty() }.mapNotNull(::absolute).toSet()
        val local = modified.map { it.toAbsolutePath().normalize() }.toSet()
        val after = KeywordOptions.snapshot(root)
        val untouched = before.filter { (file, entry) ->
            val now = after[file] ?: return@filter false
            file !in merged && now.revision == entry.revision && !now.isResultOfMerge && !now.isConflict &&
                !now.isAddedFile && !now.isRemoved && now.options.orEmpty() != entry.options.orEmpty() && entry.options != BINARY
        }
        KeywordOptions.restore(untouched.mapValues { it.value.options.orEmpty() })
        // CVS/Entries holds the time of the working file it wrote: a new time means the update fetched the file again.
        return untouched.filter { (file, entry) -> file !in local && timestamp(after.getValue(file)) != timestamp(entry) }.keys.sorted()
    }

    private fun timestamp(entry: Entry): String = entry.toString().split('/').getOrElse(3) { "" }

    /**
     * `update -kk -j [from] -j to` of [root] (decisions 3, 16) through OpenCVS's update handler into [updated]; reloads
     * the root. The files of [snapshot] that an unversioned local file is in the way of are left out: javacvs would
     * overwrite them, where cvs 1.11 refuses.
     */
    private fun update(root: Path, from: String?, to: String, snapshot: Set<String>, updated: UpdatedFiles): RootResult {
        val readOnly = CvsConfiguration.getInstance(project).MAKE_NEW_FILES_READONLY
        val settings = MergeUpdateSettings(from ?: to, if (from == null) null else to, readOnly)
        val blocked = inTheWay(root, snapshot)
        val targets = targets(root, blocked.map { root.resolve(it).normalize() }.toSet(), snapshot)
        if (targets.isEmpty()) return RootResult(null, inTheWay = blocked)
        val handler = CommandCvsHandler.createUpdateHandler(targets.toTypedArray(), settings, project, updated)
        handler.addCvsListener(UpdatedFilesProcessor(updated))
        var succeeded = false
        val error = try {
            CvsRunner.run(project, handler).also { succeeded = it == null }
        } finally {
            // Only what the update touched after a success (targeted-post-update-refresh); the whole root after a
            // failure or a cancel, which may have merged part of the files (cancellable-branch-operations decision 6).
            if (succeeded) CvsRunner.refreshUpdated(project, root, updated) else CvsRunner.refresh(project, root)
        }
        return RootResult(error, Conflicts.of(updated, binaryReplaced = true) { file -> "${BranchSwitcher.rootName(root)}/${relativeReported(root, file)}" }, blocked)
    }

    /** The files of [snapshot] (below [root]) that exist as local files without a `CVS/Entries` entry, sorted. */
    private fun inTheWay(root: Path, snapshot: Set<String>): List<String> {
        // One read of CVS/Entries per directory, not per file.
        val listed = HashMap<Path, Set<Path>>()
        return snapshot.filter { file ->
            val path = root.resolve(file).normalize()
            Files.isRegularFile(path) && path !in listed.getOrPut(path.parent) { versionedChildren(path.parent).map { it.first }.toSet() }
        }.sorted()
    }

    /**
     * What the update names to leave out [blocked]: [root] itself when nothing is blocked; otherwise each directory
     * holding a blocked file is replaced by its versioned children and the [snapshot] files and directories in it,
     * without the blocked files.
     */
    private fun targets(root: Path, blocked: Set<Path>, snapshot: Set<String>): List<FilePath> {
        val base = root.normalize()
        val sourceFiles = snapshot.map { base.resolve(it).normalize() }
        fun expand(dir: Path): List<FilePath> {
            if (blocked.none { it.startsWith(dir) }) return listOf(VcsUtil.getFilePath(dir.toFile(), true))
            val children = LinkedHashMap<Path, Boolean>()
            versionedChildren(dir).forEach { (child, isDirectory) -> children[child] = isDirectory }
            for (file in sourceFiles) {
                if (!file.startsWith(dir) || file == dir) continue
                val child = dir.resolve(dir.relativize(file).getName(0))
                children.merge(child, child != file) { a, b -> a || b }
            }
            return children.entries.sortedBy { it.key }.flatMap { (child, isDirectory) ->
                when {
                    child in blocked -> emptyList()
                    isDirectory -> expand(child)
                    else -> listOf(VcsUtil.getFilePath(child.toFile(), false))
                }
            }
        }
        return expand(base)
    }

    /**
     * The files and directories `CVS/Entries` of [dir] lists and its subdirectories with a `CVS` folder, each with
     * whether it is a directory.
     */
    private fun versionedChildren(dir: Path): List<Pair<Path, Boolean>> {
        val listed = try {
            CvsUtil.getEntriesIn(dir.toFile())?.entries.orEmpty().map { dir.resolve(it.fileName) to it.isDirectory }
        } catch (_: Exception) {
            emptyList()
        }
        val checkedOut = try {
            Files.list(dir).use { paths -> paths.filter { Files.isDirectory(it.resolve("CVS")) }.map { it to true }.toList() }
        } catch (_: Exception) {
            emptyList()
        }
        return listed + checkedOut
    }

    /** [file] (a path CVS reported) below [root], `/`-separated. */
    private fun relativeReported(root: Path, file: String): String {
        val path = try {
            Path.of(file)
        } catch (_: InvalidPathException) {
            return file
        }
        val below = if (path.isAbsolute && path.startsWith(root)) root.relativize(path) else path
        return below.toString().replace('\\', '/')
    }

    /** A path CVS reported, absolute and normalized, or null when it is no path. */
    private fun absolute(file: String): Path? = try {
        Path.of(file).toAbsolutePath().normalize()
    } catch (_: InvalidPathException) {
        null
    }

    private fun relative(root: Path, file: Path): String? {
        val path = file.toAbsolutePath().normalize()
        val base = root.toAbsolutePath().normalize()
        return if (path.startsWith(base)) base.relativize(path).toString().replace('\\', '/') else null
    }

    companion object {
        /** The update groups of the files a merge changed (local-changes-check). */
        private val MERGED_GROUPS = listOf(
            FileGroup.MERGED_ID, FileGroup.MERGED_WITH_CONFLICT_ID, CvsUpdatePolicy.BINARY_MERGED_ID, FileGroup.CREATED_ID,
        )

        private const val BINARY = "-kb"

        /** The start of the report note of a root recorded while the change list was still updating (local-changes-check). */
        const val STILL_UPDATING_NOTE = "The change list was still updating: the unfinished merge of"

        /** The report of a root a cancel interrupted after its update had started (cancellable-branch-operations decision 7). */
        const val PARTLY_MERGED = "may be partly merged; finish the merged files and Complete Merge, or roll them back and Forget Merge"

        /** The report of a root a cancel interrupted before anything was merged into it. */
        const val NOTHING_MERGED = "nothing was merged"

        /** The source's name in merge-point tags: the branch name, `TRUNK` for the trunk (decision 4). */
        fun sourceName(source: SwitchTarget): String = when (source) {
            is SwitchTarget.Branch -> source.name
            SwitchTarget.Trunk -> TRUNK
            is SwitchTarget.Date -> throw IllegalArgumentException("a date is not a merge source")
        }
    }

    /** The settings of a merge: `update -kk -j branch1 [-j branch2]`, sticky tags kept (decisions 3, 16). */
    private class MergeUpdateSettings(
        private val branch1: String,
        private val branch2: String?,
        private val readOnly: Boolean,
    ) : UpdateSettings {
        override fun getPruneEmptyDirectories(): Boolean = true
        override fun getBranch1ToMergeWith(): String = branch1
        override fun getBranch2ToMergeWith(): String? = branch2
        override fun getResetAllSticky(): Boolean = false
        override fun getDontMakeAnyChanges(): Boolean = false
        override fun getCreateDirectories(): Boolean = true
        override fun getCleanCopy(): Boolean = false
        override fun getRevisionOrDate(): RevisionOrDate = RevisionOrDate.EMPTY
        override fun getKeywordSubstitution(): KeywordSubstitution = KeywordSubstitution.KEYWORD_COMPRESSION
        override fun getMakeNewFilesReadOnly(): Boolean = readOnly
    }
}
