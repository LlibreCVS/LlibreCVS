package by.devlab.cvs.branches

import com.intellij.cvsSupport2.actions.update.UpdateByBranchUpdateSettings
import com.intellij.cvsSupport2.actions.update.UpdateSettings
import com.intellij.cvsSupport2.config.CvsConfiguration
import com.intellij.cvsSupport2.cvshandlers.CommandCvsHandler
import com.intellij.cvsSupport2.cvshandlers.CvsUpdatePolicy
import com.intellij.cvsSupport2.updateinfo.UpdatedFilesProcessor
import com.intellij.cvsSupport2.cvsoperations.dateOrRevision.RevisionOrDate
import by.devlab.cvs.update.ChangesetCutoff
import com.intellij.openapi.project.Project
import com.intellij.openapi.diagnostic.ControlFlowException
import com.intellij.openapi.progress.ProcessCanceledException
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.vcs.update.FileGroup
import com.intellij.openapi.vcs.update.UpdatedFiles
import com.intellij.vcsUtil.VcsUtil
import com.intellij.cvsSupport2.history.CvsRevisionNumber
import org.netbeans.lib.cvsclient.command.Command
import org.netbeans.lib.cvsclient.command.KeywordSubstitution
import java.nio.file.InvalidPathException
import java.nio.file.Path

/**
 * The files an update left with conflicts (notification-actions decisions 6, 12): their report [names]
 * (`<root>/<path>`), their absolute [files] and the [binary] ones of them, which CVS merged as binary files. For a
 * merge the binary files are [replaced] instead of named as conflicts (binary-merge-report): `<root>/<path> (yours:
 * .#<file>.<revision>)`; they stay in [files] and [binary], so Resolve Conflicts is offered for them.
 */
internal data class Conflicts(
    val names: List<String> = emptyList(),
    val files: List<Path> = emptyList(),
    val binary: List<Path> = emptyList(),
    val replaced: List<String> = emptyList(),
) {
    operator fun plus(other: Conflicts) =
        Conflicts(names + other.names, files + other.files, binary + other.binary, replaced + other.replaced)

    /** Whether the update left any file to check: a conflict or a replaced binary file. */
    val any: Boolean get() = names.isNotEmpty() || replaced.isNotEmpty()

    companion object {
        /**
         * The text and binary conflicts of [updated], sorted by the path CVS reported, each named by [name]. With
         * [binaryReplaced] (a join: cvs 1.11 replaces a binary file and keeps the working one as `.#<file>.<revision>`,
         * also when only one side changed it) the binary files are [replaced], not named as conflicts.
         */
        fun of(updated: UpdatedFiles, binaryReplaced: Boolean = false, name: (String) -> String): Conflicts {
            val binary = updated.getGroupById(CvsUpdatePolicy.BINARY_MERGED_ID)?.files.orEmpty().toSet()
            val reported = (updated.getGroupById(FileGroup.MERGED_WITH_CONFLICT_ID)?.files.orEmpty() + binary).sorted()
            val named = if (binaryReplaced) reported.filter { it !in binary } else reported
            val replaced = if (binaryReplaced) reported.filter { it in binary }.map { "${name(it)}${backup(it)}" } else emptyList()
            return Conflicts(named.map(name), reported.mapNotNull(::absolute), reported.filter { it in binary }.mapNotNull(::absolute), replaced)
        }

        /** ` (yours: .#<file>.<revision>)` with the file's `CVS/Entries` revision, the name cvs 1.11 gives the backup. */
        private fun backup(file: String): String {
            val path = absolute(file) ?: return ""
            val revision = entryRevision(path) ?: return ""
            return " (yours: .#${path.fileName}.$revision)"
        }

        private fun absolute(file: String): Path? = try {
            Path.of(file).toAbsolutePath().normalize()
        } catch (_: InvalidPathException) {
            null
        }
    }
}

/** Where a switch takes the roots: a branch, the trunk, or the trunk as of a changeset's cut-off. */
sealed interface SwitchTarget {
    val text: String

    /** The verb that names going to this target in a question: `Switch`, or `Update` for a date. */
    val verb: String get() = "Switch"

    data class Branch(val name: String) : SwitchTarget {
        override val text: String get() = name
    }

    data object Trunk : SwitchTarget {
        override val text: String get() = "the trunk"
    }

    /**
     * The trunk as of [cutoff] (`update -D`, changeset-update design decision 9): the roots or a folder become sticky on
     * that date.
     */
    data class Date(val cutoff: ChangesetCutoff) : SwitchTarget {
        override val text: String get() = "the trunk as of ${cutoff.localText}"
        override val verb: String get() = "Update"
    }
}

/** A next step a report offers in its notification (notification-actions decision 6). */
sealed interface ReportAction {
    /** Opens the merge dialog for the [files] that still have conflicts; [binary] ones are kept while they exist. */
    data class ResolveConflicts(val files: List<Path>, val binary: List<Path> = emptyList()) : ReportAction

    /** Puts the working-copy [roots] back on the trunk the way the branch popup's Back to Trunk does. */
    data class BackToTrunk(val roots: List<Path>) : ReportAction

    /** Opens the branch popup, where a root's submenu shows its unfinished merge. */
    data object ShowMerge : ReportAction
}

/** How every skip reason for a root's unfinished merge starts (notification-actions decision 11). */
internal const val UNFINISHED_MERGE = "unfinished merge of"

/**
 * What an action over the roots did, for its one notification (design decision 9): the roots switched (or given the
 * branch), the roots skipped with the reason, the files left with conflicts and the roots that failed with the error.
 * [conflictFiles] are the conflicting files as absolute paths, [binaryConflictFiles] those of them CVS merged as binary
 * files, [backToTrunk] the roots an update to a date updated (notification-actions decisions 2, 6, 12) and [replaced]
 * the binary files a merge replaced, with their backups (binary-merge-report).
 */
data class BranchReport(
    val title: String,
    val switched: List<String>,
    val skipped: List<Pair<String, String>>,
    val conflicts: List<String>,
    val failed: List<Pair<String, String>>,
    val switchedLabel: String = "Switched",
    val notes: List<String> = emptyList(),
    val conflictFiles: List<Path> = emptyList(),
    val binaryConflictFiles: List<Path> = emptyList(),
    val backToTrunk: List<Path> = emptyList(),
    val cancelled: List<Pair<String, String>> = emptyList(),
    val replaced: List<String> = emptyList(),
) {
    /** The next steps the notification offers, in this order (notification-actions decisions 6, 11). */
    val actions: List<ReportAction>
        get() = buildList {
            if (conflictFiles.isNotEmpty()) add(ReportAction.ResolveConflicts(conflictFiles, binaryConflictFiles))
            if (backToTrunk.isNotEmpty()) add(ReportAction.BackToTrunk(backToTrunk))
            if (skipped.any { (_, reason) -> reason.startsWith(UNFINISHED_MERGE) }) add(ReportAction.ShowMerge)
        }

    /**
     * One line per kind: `Switched: a, b`, the notes, `Cancelled: a: may be partly switched…`, `Skipped: b: already on
     * X`, `Conflicts: a/f`, the replaced binary files, `Failed: a: error`.
     */
    fun text(): String = buildList {
        if (switched.isNotEmpty()) add("$switchedLabel: ${switched.joinToString(", ")}")
        addAll(notes)
        if (cancelled.isNotEmpty()) add("Cancelled: ${cancelled.joinToString("; ") { (root, text) -> "$root: $text" }}")
        if (skipped.isNotEmpty()) add("Skipped: ${skipped.joinToString("; ") { (root, reason) -> "$root: $reason" }}")
        if (conflicts.isNotEmpty()) add("Conflicts: ${conflicts.joinToString(", ")}")
        if (replaced.isNotEmpty()) add("$REPLACED: ${replaced.joinToString(", ")}")
        if (failed.isNotEmpty()) add("Failed: ${failed.joinToString("; ") { (root, error) -> "$root: $error" }}")
    }.joinToString("\n")

    companion object {
        /** The skip reason of a root a cancelled operation did not reach (cancellable-branch-operations decision 9). */
        const val CANCELLED = "cancelled"

        /** The start of the report line of the binary files a merge replaced (binary-merge-report). */
        const val REPLACED = "Binary files replaced by the merged revision, check them"
    }
}

/**
 * Switches roots to a branch or back to the trunk (design decisions 7, 9, 14, 19): plans each root (switched, or
 * skipped with the reason), then updates the switched roots one after another; a failure in one root does not stop
 * the others and nothing is rolled back. One notification reports the result.
 */
class BranchSwitcher internal constructor(
    private val project: Project,
    private val prompts: BranchPrompts,
    internal val shelf: ShelvedSwitch,
) {

    constructor(project: Project, prompts: BranchPrompts = BranchPrompts.UI) : this(project, prompts, ShelvedSwitch(project))

    /** One root of a switch: switched, or skipped for [skip]. */
    data class Step(val root: Path, val name: String, val skip: String?)

    /**
     * Each root of [roots] switched or skipped: a root whose list lacks the branch is skipped before any CVS call
     * (design decision 7); a root already on the target with no file elsewhere is skipped, a mixed one is switched
     * (decision 19). Reads only the working copy's administrative files and the remembered lists.
     */
    fun plan(target: SwitchTarget, roots: List<Path>): List<Step> {
        val lists = BranchListService.getInstance(project)
        val merges = MergeService.getInstance(project)
        val states = BranchStateService.getInstance(project)
        return roots.map { root ->
            val name = if (target is SwitchTarget.Date) pathName(root) else rootName(root)
            // A folder (update to a date) is checked by the root that holds it (changeset-update decision 17).
            val owner = if (target is SwitchTarget.Date) workingCopyRoot(root) ?: root else root
            val state = BranchState.read(owner)
            // The merged edits must not travel to another branch (cvs-branch-merge decision 15).
            val unfinished = merges.unfinished(owner)?.let { "$UNFINISHED_MERGE ${it.source}" }
            val skip = unfinished ?: when (target) {
                is SwitchTarget.Branch -> when {
                    lists.list(root)?.branches?.contains(target.name) != true -> "lacks the branch ${target.name}"
                    state == BranchState(BranchKind.BRANCH, target.name) && states.mixedFiles(root) == 0 -> "already on ${target.name}"
                    else -> null
                }
                SwitchTarget.Trunk ->
                    if (state == BranchState.TRUNK && states.mixedFiles(root) == 0) "already on the trunk" else null
                // Only the trunk or a date is updated to a date; a root that went to a branch or a tag after the action
                // was enabled is skipped (changeset-update decisions 4, 6, 12). No branch list or "already on" check.
                is SwitchTarget.Date -> when (state.kind) {
                    BranchKind.BRANCH -> "on branch ${state.name}"
                    BranchKind.TAG -> "on tag ${state.name}"
                    BranchKind.TRUNK, BranchKind.DATE -> null
                }
            }
            Step(root, name, skip)
        }
    }

    /**
     * Switches [roots] to [target] on the calling thread (never the UI thread), shows the report and returns it.
     */
    fun switch(target: SwitchTarget, roots: List<Path>): BranchReport? {
        val planned = plan(target, roots)
        // A branch on part of a root is confirmed first (design decision 20); Back to Trunk is not affected.
        // After a cancel during the preparation nothing is asked: the updates end in the cancel report (decision 16).
        val steps = if (target is SwitchTarget.Branch && !isCancelled()) confirmPartial(target.name, planned) ?: return null else planned
        // Uncommitted changes are confirmed before anything changes (design decision 8); without any, nothing is asked.
        val changes = uncommittedChanges(steps.filter { it.skip == null })
        val choice = if (!changes.ask || isCancelled()) SwitchChoice.SWITCH else prompts.confirmSwitch(project, target.verb, target.text, changes.counts, changes.incomplete)
        if (choice == SwitchChoice.CANCEL) return null
        val switched = ArrayList<String>()
        val updated = ArrayList<Path>()
        var conflicts = Conflicts()
        val failed = ArrayList<Pair<String, String>>()
        val active = steps.filter { it.skip == null }
        // The roots a cancel left unreached: every active one until its update started.
        val reached = HashSet<Step>()
        val cancelled = ArrayList<Pair<String, String>>()
        var wasCancelled = false
        val updates: () -> Unit = {
            // Caught inside the shelf's restore `finally`, so the restore notes join the cancel report (decision 14).
            var current: Step? = null
            try {
                for (step in active) {
                    ProgressManager.checkCanceled()
                    current = step
                    reached += step
                    val result = update(step.root, target, step.name)
                    current = null
                    if (result.error != null) {
                        failed += step.name to result.error
                        continue
                    }
                    switched += step.name
                    updated.add(step.root)
                    conflicts += result.conflicts
                }
            } catch (_: ProcessCanceledException) {
                wasCancelled = true
                current?.let { cancelled += it.name to cancelText(target) }
            }
        }
        // Shelve and Switch: the edits are set aside around the updates and brought back (shelve-and-switch decision 13).
        // A cancel anywhere after the prompts ends in the report (decision 12), also one while shelving.
        val notes = try {
            if (choice == SwitchChoice.SHELVE_AND_SWITCH) {
                val outcome = shelf.around(target, active, updates)
                failed += outcome.failed
                // A cancel while shelving or reverting ends the switch before any root (shelve-switch-cancel).
                if (outcome.cancelled) wasCancelled = true
                outcome.notes
            } else {
                updates()
                emptyList()
            }
        } catch (_: ProcessCanceledException) {
            wasCancelled = true
            emptyList()
        }
        val title = when (target) {
            is SwitchTarget.Branch -> "Switch to ${target.name}"
            SwitchTarget.Trunk -> "Back to trunk"
            is SwitchTarget.Date -> "Update to ${target.cutoff.localText}"
        }
        val label = if (target is SwitchTarget.Date) "Updated" else "Switched"
        val skipped = steps.mapNotNull { step ->
            (step.skip ?: BranchReport.CANCELLED.takeIf { wasCancelled && step !in reached })?.let { step.name to it }
        }
        val report = BranchReport(
            title, switched, skipped, conflicts.names, failed, switchedLabel = label, notes = notes,
            conflictFiles = conflicts.files, binaryConflictFiles = conflicts.binary,
            backToTrunk = if (target is SwitchTarget.Date) backToTrunk(updated) else emptyList(), cancelled = cancelled,
        )
        CvsRunner.notify(project, report)
        return report
    }

    /** What the report says of a root whose update a cancel interrupted (cancellable-branch-operations decision 9). */
    private fun cancelText(target: SwitchTarget): String =
        if (target is SwitchTarget.Date) PARTLY_UPDATED else PARTLY_SWITCHED

    /**
     * The working-copy roots that hold the [updated] paths of an update to a date, each once: a root itself, a folder's
     * root (notification-actions decision 2).
     */
    private fun backToTrunk(updated: List<Path>): List<Path> =
        updated.map { path -> workingCopyRoot(path)?.takeIf { it != path.toAbsolutePath().normalize() } ?: path }
            .distinctBy { it.toAbsolutePath().normalize() }

    /** What updating one root did: the CVS [error], or null, and the files left with [conflicts]. */
    internal data class UpdateResult(val error: String?, val conflicts: Conflicts)

    /**
     * Updates the working copy [root] (a root, or a folder of one for a date) to [target] with OpenCVS's update handler
     * (`update -r`, `update -A` or `update -D`, design decision 14) and reloads it from disk; the conflicts are named
     * below [name].
     */
    internal fun update(root: Path, target: SwitchTarget, name: String = rootName(root)): UpdateResult {
        val readOnly = CvsConfiguration.getInstance(project).MAKE_NEW_FILES_READONLY
        val updated = UpdatedFiles.create()
        val settings = when (target) {
            is SwitchTarget.Branch -> UpdateByBranchUpdateSettings(target.name, readOnly)
            SwitchTarget.Trunk -> TrunkUpdateSettings(readOnly)
            is SwitchTarget.Date -> DateUpdateSettings(target.cutoff.utcText, readOnly)
        }
        val files = arrayOf(VcsUtil.getFilePath(root.toFile(), true))
        var succeeded = false
        val error = try {
            val handler = CommandCvsHandler.createUpdateHandler(files, settings, project, updated)
            // What CvsUpdateEnvironment does: the processor sorts CVS's per-file answers into the update groups.
            handler.addCvsListener(UpdatedFilesProcessor(updated))
            CvsRunner.run(project, handler).also { succeeded = it == null }
        } catch (e: Exception) {
            // A cancel or another control-flow exception ends the operation; it is not a root's failure (decision 22).
            if (e is ControlFlowException) throw e
            e.message ?: e.toString()
        } finally {
            // Only what the update touched after a success (targeted-post-update-refresh); the whole root after a
            // failure or a cancel, which may have left it partly updated (cancellable-branch-operations decision 6).
            if (succeeded) CvsRunner.refreshUpdated(project, root, updated) else CvsRunner.refresh(project, root)
        }
        return UpdateResult(error, Conflicts.of(updated) { relative(root, name, it) })
    }

    /**
     * Switches [roots] to [target] in a background task (called from the popup on the UI thread), unless another branch
     * operation runs (design decision 21).
     */
    fun start(target: SwitchTarget, roots: List<Path>) {
        BranchOperations.getInstance(project).queue("${if (target is SwitchTarget.Date) "Updating" else "Switching"} to ${target.text}", cancellable = true) {
            switch(target, roots)
        }
    }

    /**
     * Asks about the switched roots of [steps] that [branch] covers only in part by their remembered counts (design
     * decision 20): the steps unchanged for Switch, with those roots skipped for Skip, null for Cancel. Nothing is asked
     * when no root is partial.
     */
    internal fun confirmPartial(branch: String, steps: List<Step>): List<Step>? {
        val lists = BranchListService.getInstance(project)
        val partial = steps.filter { it.skip == null }.mapNotNull { step -> lists.list(step.root)?.partial(branch)?.let { step to it } }
        if (partial.isEmpty()) return steps
        return when (prompts.confirmPartialBranch(project, branch, partial.associate { (step, coverage) -> step.name to coverage })) {
            PartialBranchChoice.SWITCH -> steps
            PartialBranchChoice.SKIP -> {
                val skipped = partial.map { it.first }.toSet()
                steps.map { if (it in skipped) it.copy(skip = PARTIAL) else it }
            }
            PartialBranchChoice.CANCEL -> null
        }
    }

    /**
     * The number of changed files per root of [steps] (root name → count, roots without changes left out), from the
     * IDE's change list after it took in the current disk state; no server is contacted (design decision 8). Incomplete
     * when the change list was still updating (local-changes-check).
     */
    internal fun uncommittedChanges(steps: List<Step>): UncommittedChanges {
        val snapshot = LocalChanges.read(project, steps.map { it.root })
        val counts = LinkedHashMap<String, Int>()
        for (step in steps) {
            val count = snapshot.files[step.root].orEmpty().size
            if (count > 0) counts[step.name] = count
        }
        return UncommittedChanges(counts, incomplete = steps.isNotEmpty() && !snapshot.complete)
    }

    /** The changed files per root name, [incomplete] when the change list was still updating: then the user is asked. */
    internal data class UncommittedChanges(val counts: Map<String, Int>, val incomplete: Boolean) {
        val ask: Boolean get() = counts.isNotEmpty() || incomplete
    }

    /** [file] (a path CVS reported while updating [path]) as `<name>/<path below [path]>`. */
    private fun relative(path: Path, name: String, file: String): String {
        val reported = try {
            Path.of(file)
        } catch (_: InvalidPathException) {
            return file
        }
        val below = if (reported.isAbsolute && reported.startsWith(path)) path.relativize(reported) else reported
        return "$name/${below.toString().replace('\\', '/')}"
    }

    /**
     * The name [path] is reported by: a root's directory name, or for a folder inside a root (changeset-update decision
     * 10) the root's name and the folder's path below it, e.g. `module/dir`.
     */
    internal fun pathName(path: Path): String {
        val normalized = path.toAbsolutePath().normalize()
        val root = workingCopyRoot(normalized)
        if (root == null || root == normalized) return rootName(path)
        return "${rootName(root)}/${root.relativize(normalized).toString().replace('\\', '/')}"
    }

    /**
     * The working-copy root of the project that holds [path] (the innermost one), from the roots the branch state
     * knows: a mapped folder above several checkouts is not a root itself (design decision 17), or null.
     */
    internal fun workingCopyRoot(path: Path): Path? =
        BranchStateService.getInstance(project).rootFor(path.toAbsolutePath().normalize().toString())?.path

    companion object {
        /** The report of a root a cancel interrupted during a switch or Back to Trunk (cancellable-branch-operations decision 9). */
        const val PARTLY_SWITCHED = "may be partly switched; run the switch again"

        /** The report of a root a cancel interrupted during Update to This Changeset (decision 9). */
        const val PARTLY_UPDATED = "may be partly updated; run Update to This Changeset again"

        /** Why a root that a branch covers only in part was skipped (design decision 20). */
        const val PARTIAL = "branch covers only part of the root"

        /** The name a root is reported by: its directory's name. */
        fun rootName(root: Path): String = root.fileName?.toString() ?: root.toString()
    }

    /** The update settings of a switch back to the trunk: `update -A`, reset sticky tags (design decision 14). */
    private class TrunkUpdateSettings(private val readOnly: Boolean) : UpdateSettings {
        override fun getPruneEmptyDirectories(): Boolean = true
        override fun getBranch1ToMergeWith(): String? = null
        override fun getBranch2ToMergeWith(): String? = null
        override fun getResetAllSticky(): Boolean = true
        override fun getDontMakeAnyChanges(): Boolean = false
        override fun getCreateDirectories(): Boolean = true
        override fun getCleanCopy(): Boolean = false
        override fun getRevisionOrDate(): RevisionOrDate = RevisionOrDate.EMPTY
        override fun getKeywordSubstitution(): KeywordSubstitution? = null
        override fun getMakeNewFilesReadOnly(): Boolean = readOnly
    }

    /**
     * The update settings of an update to a date (changeset-update decision 9): `update -D <date>` without `-A`, which
     * replaces the sticky tags with the date; directories pruned and created as for the trunk.
     */
    private class DateUpdateSettings(date: String, private val readOnly: Boolean) : UpdateSettings {
        private val revisionOrDate = UtcDate(date)
        override fun getPruneEmptyDirectories(): Boolean = true
        override fun getBranch1ToMergeWith(): String? = null
        override fun getBranch2ToMergeWith(): String? = null
        override fun getResetAllSticky(): Boolean = false
        override fun getDontMakeAnyChanges(): Boolean = false
        override fun getCreateDirectories(): Boolean = true
        override fun getCleanCopy(): Boolean = false
        override fun getRevisionOrDate(): RevisionOrDate = revisionOrDate
        override fun getKeywordSubstitution(): KeywordSubstitution? = null
        override fun getMakeNewFilesReadOnly(): Boolean = readOnly
    }

    /**
     * A date sent as it is, e.g. `2026-11-27 06:32:10 UTC` (changeset-update decision 8): OpenCVS's own
     * `RevisionOrDateImpl` drops the zone, and the server would read the date in its local time zone.
     */
    private class UtcDate(private val date: String) : RevisionOrDate {
        override fun setForCommand(command: Command) = command.setUpdateByRevisionOrDate(null, date)
        override fun getRevision(): String = "HEAD"
        override fun getCvsRevisionNumber(): CvsRevisionNumber? = null
    }
}
