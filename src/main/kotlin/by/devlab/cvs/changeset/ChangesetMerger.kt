package by.devlab.cvs.changeset

import by.devlab.cvs.branches.BranchKind
import by.devlab.cvs.branches.BranchOperations
import by.devlab.cvs.branches.BranchPrompts
import by.devlab.cvs.branches.BranchReport
import by.devlab.cvs.branches.BranchState
import by.devlab.cvs.branches.BranchSwitcher
import by.devlab.cvs.branches.Conflicts
import by.devlab.cvs.branches.CvsRunner
import by.devlab.cvs.branches.LocalChanges
import by.devlab.cvs.branches.MixedScan
import by.devlab.cvs.branches.isCancelled
import by.devlab.cvs.changeset.ChangesetJoins.Direction
import by.devlab.cvs.changeset.ChangesetJoins.Join
import com.intellij.cvsSupport2.CvsUtil
import com.intellij.cvsSupport2.actions.update.UpdateSettings
import com.intellij.cvsSupport2.application.CvsEntriesManager
import com.intellij.cvsSupport2.changeBrowser.CvsChangeList
import com.intellij.cvsSupport2.config.CvsConfiguration
import com.intellij.cvsSupport2.connections.CvsRootParser
import com.intellij.cvsSupport2.cvshandlers.CommandCvsHandler
import com.intellij.cvsSupport2.cvshandlers.CvsUpdatePolicy
import com.intellij.cvsSupport2.cvsoperations.cvsMessages.CvsMessagesAdapter
import com.intellij.cvsSupport2.cvsoperations.dateOrRevision.RevisionOrDate
import com.intellij.cvsSupport2.updateinfo.UpdatedFilesProcessor
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.progress.ProcessCanceledException
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.vcs.update.UpdatedFiles
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VfsUtil
import com.intellij.vcsUtil.VcsUtil
import org.netbeans.lib.cvsclient.admin.Entries
import org.netbeans.lib.cvsclient.admin.Entry
import org.netbeans.lib.cvsclient.command.KeywordSubstitution
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Merges one committed changeset, from the trunk or a branch, into the project's CVS working copies, or undoes it there
 * (single-changeset-merge design decisions 3-18, branch-changeset-merge design decision 7): one keyword-safe join per
 * file (`update -kk -j a [-j b]`), each file's previous `CVS/Entries` options put back right after its join; nothing is
 * committed and no tag is moved.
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

    /**
     * Merges or undoes [changeset] in [roots] on the calling thread (never the UI thread), shows the report and returns
     * it; null when the user declined the local-changes confirmation (decision 9).
     */
    fun run(changeset: CvsChangeList, direction: Direction, roots: List<Path>): BranchReport? {
        val plans = plan(changeset, direction, roots)
        val active = plans.filter { it.skip == null }
        val snapshot = LocalChanges.read(project, active.map { it.root })
        val modified = snapshot.files.values.flatten().map(::normalized).toSet()
        // Only the changeset's own files with local changes are confirmed, once, before anything changes; while the
        // change list is still updating it may lack some, so the user is asked all the same (targeted-post-update-refresh).
        val changes = active.associate { plan -> plan.name to plan.files.count { normalized(it.file) in modified } }.filterValues { it > 0 }
        val incomplete = active.isNotEmpty() && !snapshot.complete
        // After a cancel during the preparation nothing is asked: the loop ends in the cancel report.
        if ((changes.isNotEmpty() || incomplete) && !isCancelled() &&
            !prompts.confirmMerge(project, subject(changeset, direction), changes, incomplete)
        ) {
            return null
        }
        val merged = ArrayList<String>()
        var conflicts = Conflicts()
        val failed = ArrayList<Pair<String, String>>()
        val headUpdated = ArrayList<String>()
        val notChanged = ArrayList<String>()
        // A cancel ends the loop in the report, like a cancelled branch merge: the root it interrupted may be partly
        // merged, the roots not reached are cancelled.
        val reached = HashSet<RootPlan>()
        val cancelled = ArrayList<Pair<String, String>>()
        var wasCancelled = false
        var current: RootPlan? = null
        val joined = AtomicBoolean()
        try {
            for (plan in active) {
                ProgressManager.checkCanceled()
                current = plan
                reached += plan
                joined.set(false)
                val result = try {
                    mergeRoot(plan, modified, joined)
                } finally {
                    CvsRunner.refresh(project, plan.root)
                }
                current = null
                failed += result.failedFiles
                if (result.rootError != null) {
                    failed += plan.name to result.rootError
                    continue
                }
                if (result.applied) merged += plan.name
                conflicts += result.conflicts
                headUpdated += result.headUpdated
                notChanged += result.notChanged
            }
        } catch (_: ProcessCanceledException) {
            wasCancelled = true
            current?.let { cancelled += it.name to if (joined.get()) PARTLY_MERGED else NOTHING_MERGED }
        }
        val skipped = plans.mapNotNull { plan ->
            (plan.skip ?: BranchReport.CANCELLED.takeIf { wasCancelled && plan !in reached })?.let { plan.name to it }
        } + active.filter { !wasCancelled || it in reached }.flatMap { it.skippedFiles }
        val notes = buildList {
            if (headUpdated.isNotEmpty()) add("$ALSO_UPDATED ${headUpdated.joinToString(", ")}")
            notChanged.forEach { add("Not changed: $it") }
            if (incomplete) add(STILL_UPDATING_NOTE)
        }
        val report = BranchReport(
            title(changeset, direction), merged, skipped, conflicts.names, failed,
            switchedLabel = if (direction == Direction.MERGE) "Merged" else "Undone", notes = notes,
            conflictFiles = conflicts.files, binaryConflictFiles = conflicts.binary, cancelled = cancelled, replaced = conflicts.replaced,
        )
        CvsRunner.notify(project, report)
        return report
    }

    /** Runs [run] in a background task as the project's branch operation, cancellable (decision 3). */
    fun start(changeset: CvsChangeList, direction: Direction, roots: List<Path>) {
        val title = if (direction == Direction.MERGE) "Merging changeset ${changeset.number}" else "Undoing changeset ${changeset.number}"
        BranchOperations.getInstance(project).queue(title, cancellable = true) { run(changeset, direction, roots) }
    }

    /** What one root's joins did. */
    private class RootResult(
        val rootError: String? = null,
        val applied: Boolean = false,
        val failedFiles: List<Pair<String, String>> = emptyList(),
        val conflicts: Conflicts = Conflicts(),
        val headUpdated: List<String> = emptyList(),
        val notChanged: List<String> = emptyList(),
    )

    /**
     * Joins each file of [plan] (decisions 3, 6, 10, 16, 17, 18): a first join in which no CVS command started (an
     * offline or unreachable root, a failed login) fails the root, any other error fails only its file. [joined] is
     * set once a join has started.
     */
    private fun mergeRoot(plan: RootPlan, modified: Set<Path>, joined: AtomicBoolean): RootResult {
        var applied = false
        var ran = false
        val failedFiles = ArrayList<Pair<String, String>>()
        var conflicts = Conflicts()
        val headUpdated = ArrayList<String>()
        val notChanged = ArrayList<String>()
        for (step in plan.files) {
            ProgressManager.checkCanceled()
            ProgressManager.getInstance().progressIndicator?.text2 = step.name
            val before = entry(step.file)
            // javacvs would overwrite an unversioned local file the join creates; cvs 1.11 refuses (decision 19).
            if (before == null && Files.exists(step.file)) {
                failedFiles += step.name to inTheWay(step.file.fileName.toString())
                continue
            }
            val messages = ArrayList<String>()
            val updated = UpdatedFiles.create().also { CvsUpdatePolicy.fillGroups(it) }
            val started = AtomicInteger()
            joined.set(true)
            val error = try {
                join(step, updated, messages, started)
            } finally {
                restoreOptions(step.file, before)
            }
            if (error != null && started.get() == 0 && !ran) return RootResult(rootError = error, failedFiles = failedFiles)
            ran = true
            if (error != null) {
                failedFiles += step.name to error
                continue
            }
            val fileConflicts = Conflicts.of(updated, binaryReplaced = true) { step.name }
            conflicts += fileConflicts
            val after = entry(step.file)
            val toHead = before != null && after != null && before.revision != after.revision &&
                !isAddedOrRemoved(before) && !isAddedOrRemoved(after)
            if (toHead) headUpdated += step.name
            val changed = fileConflicts.any ||
                (after != null && (after.isResultOfMerge || isAddedOrRemoved(after) || after.isConflict))
            // A root counts as merged only when one of its files changed: by the join, or by coming to its head.
            if (changed || toHead) applied = true
            if (!changed) {
                val message = messages.joinToString("; ").ifEmpty { ALREADY_CONTAINS }
                // `update -kk` re-fetched the file with compressed keywords: fetch it again with its own option.
                val problem = if (normalized(step.file) !in modified && after != null && Files.isRegularFile(step.file)) {
                    reexpand(step.file)
                } else {
                    null
                }
                notChanged += "${step.name}: $message" + (problem?.let { " ($it)" } ?: "")
            }
        }
        return RootResult(null, applied, failedFiles, conflicts, headUpdated, notChanged)
    }

    /**
     * `update -kk -j a [-j b]` of the one file of [step] (decision 3); the CVS error, or null. [started] counts the CVS
     * commands that started.
     */
    private fun join(step: FileStep, updated: UpdatedFiles, messages: MutableList<String>, started: AtomicInteger): String? {
        val readOnly = CvsConfiguration.getInstance(project).MAKE_NEW_FILES_READONLY
        val settings = FileUpdateSettings(step.join.first, step.join.second, KeywordSubstitution.KEYWORD_COMPRESSION, readOnly)
        val handler = CommandCvsHandler.createUpdateHandler(arrayOf(VcsUtil.getFilePath(step.file.toFile(), false)), settings, project, updated)
        handler.addCvsListener(UpdatedFilesProcessor(updated))
        handler.addCvsListener(object : CvsMessagesAdapter() {
            // OpenCVS fires it once per command, after the login.
            override fun commandStarted(command: String) {
                started.incrementAndGet()
            }
        })
        // Only CVS's own lines: the tagged-text (MT) lines of a file update are not messages.
        return CvsRunner.run(project, handler, onMessage = { line -> line.trim().takeUnless { TAGGED_TEXT.matches(it) }?.let { messages += it } })
    }

    /**
     * Moves [file] aside and fetches it again with a plain `update` (decision 18), so its keywords expand. When the
     * fetch fails or is cancelled the file is moved back, so it is never lost; returns what went wrong, or null.
     */
    private fun reexpand(file: Path): String? {
        val aside = file.resolveSibling(".#${file.fileName}.librecvs-${System.nanoTime()}")
        try {
            // A rename also works for a read-only file, which Windows does not let delete.
            Files.move(file, aside)
        } catch (e: IOException) {
            return "$KEYWORDS_COMPRESSED: ${e.message ?: e.javaClass.simpleName}"
        }
        var fetched = false
        try {
            refreshFolder(file)
            val readOnly = CvsConfiguration.getInstance(project).MAKE_NEW_FILES_READONLY
            val settings = FileUpdateSettings(null, null, null, readOnly)
            val handler = CommandCvsHandler.createUpdateHandler(arrayOf(VcsUtil.getFilePath(file.toFile(), false)), settings, project, UpdatedFiles.create())
            val error = CvsRunner.run(project, handler)
            fetched = error == null && Files.isRegularFile(file)
            return if (fetched) null else "$KEYWORDS_COMPRESSED: ${error ?: "CVS did not fetch the file"}"
        } finally {
            ProgressManager.getInstance().executeNonCancelableSection {
                try {
                    if (fetched) {
                        aside.toFile().setWritable(true)
                        Files.deleteIfExists(aside)
                    } else {
                        Files.move(aside, file, StandardCopyOption.REPLACE_EXISTING)
                        refreshFolder(file)
                    }
                } catch (e: IOException) {
                    LOG.warn("Could not clean up $aside after fetching $file again", e)
                }
            }
        }
    }

    /** Makes the IDE see [file]'s folder as it is on disk: OpenCVS tells the server about files from the VFS. */
    private fun refreshFolder(file: Path) {
        LocalFileSystem.getInstance().refreshAndFindFileByNioFile(file.parent)?.let { VfsUtil.markDirtyAndRefresh(false, false, true, it) }
    }

    /**
     * Puts [before]'s options back in [file]'s `CVS/Entries` line (decision 6): none when the file had no entry; a
     * `-kb` entry is never touched. Also under a cancelled indicator.
     */
    private fun restoreOptions(file: Path, before: Entry?) {
        ProgressManager.getInstance().executeNonCancelableSection {
            val after = entry(file) ?: return@executeNonCancelableSection
            val options = before?.options.orEmpty()
            val current = after.options.orEmpty()
            if (current == options || current == BINARY) return@executeNonCancelableSection
            val fields = after.toString().split('/').toMutableList()
            fields[4] = options
            try {
                // The lock OpenCVS's own batch write of CVS/Entries takes.
                synchronized(Entries::class.java) {
                    CvsUtil.saveEntryForFile(file.toFile(), Entry.createEntryForLine(fields.joinToString("/")))
                }
            } catch (e: IOException) {
                LOG.warn("Could not restore the keyword option of $file", e)
                return@executeNonCancelableSection
            }
            LocalFileSystem.getInstance().refreshAndFindFileByNioFile(file.parent)?.let {
                CvsEntriesManager.getInstance().clearCachedEntriesFor(it)
            }
        }
    }

    /** [file]'s `CVS/Entries` entry read from disk, or null. */
    private fun entry(file: Path): Entry? = try {
        CvsUtil.getEntriesIn(file.parent.toFile())?.getEntry(file.fileName.toString())
    } catch (_: Exception) {
        null
    }

    private fun isAddedOrRemoved(entry: Entry): Boolean = entry.isAddedFile || entry.isRemoved

    /** [path] (relative to the repository root) below the module path [module], or null when it lies elsewhere. */
    private fun local(module: String?, path: String): String? = when {
        module == null -> null
        module.isEmpty() -> path
        path.startsWith("$module/") -> path.substring(module.length + 1)
        else -> null
    }

    /** The settings of one file's update: `-j branch1 [-j branch2]` when given, [keywords], sticky tags kept. */
    private class FileUpdateSettings(
        private val branch1: String?,
        private val branch2: String?,
        private val keywords: KeywordSubstitution?,
        private val readOnly: Boolean,
    ) : UpdateSettings {
        override fun getPruneEmptyDirectories(): Boolean = true
        override fun getBranch1ToMergeWith(): String? = branch1
        override fun getBranch2ToMergeWith(): String? = branch2
        override fun getResetAllSticky(): Boolean = false
        override fun getDontMakeAnyChanges(): Boolean = false
        override fun getCreateDirectories(): Boolean = true
        override fun getCleanCopy(): Boolean = false
        override fun getRevisionOrDate(): RevisionOrDate = RevisionOrDate.EMPTY
        override fun getKeywordSubstitution(): KeywordSubstitution? = keywords
        override fun getMakeNewFilesReadOnly(): Boolean = readOnly
    }

    companion object {
        const val NOT_ON_TRUNK_OR_BRANCH = "not on the trunk or a branch"
        const val NO_FILES = "has none of the changeset's files"
        const val NO_FOLDER = "its folder is not in the working copy"
        const val ALREADY_CONTAINS = "already contains the changeset"

        /** Added to a "Not changed" note when the file could not be fetched again with its keywords expanded. */
        const val KEYWORDS_COMPRESSED = "its keywords stay compressed"
        const val ALSO_UPDATED = "Also updated to the head of its branch:"

        /** The report note of a run asked while the change list was still updating (targeted-post-update-refresh). */
        const val STILL_UPDATING_NOTE = "The change list was still updating: uncommitted changes may be mixed with the changeset."

        /** The report of a root a cancel interrupted after a join of its files had started (decision 13). */
        const val PARTLY_MERGED = "may be partly merged"

        private const val BINARY = "-kb"

        /** A tagged-text line of the CVS protocol (`+updated`, `text U`, `fname a.txt`, `newline`, `-updated`). */
        private val TAGGED_TEXT = Regex("[+-][a-z]+|(text|fname|date|rev)( .*)?|newline")

        private val LOG = logger<ChangesetMerger>()

        /** The report of a root a cancel interrupted before a join of its files had started. */
        const val NOTHING_MERGED = "nothing was merged"

        /** The failure of a file whose join would replace an unversioned local file (decision 19), in CVS's words. */
        fun inTheWay(name: String): String = "move away $name; it is in the way"

        private fun normalized(path: Path): Path = path.toAbsolutePath().normalize()

        /** What the local-changes confirmation names (decision 9): `changeset <n>`, or its reverse for an undo. */
        private fun subject(changeset: CvsChangeList, direction: Direction): String = when (direction) {
            Direction.MERGE -> "changeset ${changeset.number}"
            Direction.UNDO -> "the reverse of changeset ${changeset.number}"
        }

        /** The report title (decision 13): the changeset's number and its comment's first line. */
        fun title(changeset: CvsChangeList, direction: Direction): String {
            val text = when (direction) {
                Direction.MERGE -> "Merge changeset ${changeset.number} into current"
                Direction.UNDO -> "Undo changeset ${changeset.number}"
            }
            val comment = changeset.comment.orEmpty().lineSequence().firstOrNull { it.isNotBlank() }?.trim()
            return if (comment.isNullOrEmpty()) text else "$text: $comment"
        }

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
