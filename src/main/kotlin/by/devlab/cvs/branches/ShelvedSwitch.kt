package by.devlab.cvs.branches

import com.intellij.cvsSupport2.config.CvsConfiguration
import com.intellij.cvsSupport2.cvshandlers.CommandCvsHandler
import com.intellij.openapi.diagnostic.ControlFlowException
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.diff.impl.patch.ApplyPatchStatus
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.vcs.FilePath
import com.intellij.openapi.vcs.changes.Change
import com.intellij.openapi.vcs.changes.ChangeListManager
import com.intellij.openapi.vcs.changes.shelf.ShelveChangesManager
import com.intellij.openapi.vcs.changes.shelf.ShelvedChangeList
import java.nio.file.Path

private val LOG = logger<ShelvedSwitch>()

/**
 * Shelve and Switch (shelve-and-switch decisions 4, 5, 6, 11, 12, 13, 16): puts the modified files under the switched
 * paths on the IDE shelf, one shelf per change list, without the IDE's rollback; returns them to their base revisions
 * with OpenCVS's restore handler on the calling thread; after the switch unshelves every shelf into the change list it
 * came from. Files scheduled for addition or removal are left for CVS to carry over. Only public IDE API is used.
 *
 * [shelve] writes one shelf (the shelf manager's `shelveChanges` without rollback); tests replace it to make it fail.
 */
internal class ShelvedSwitch(
    private val project: Project,
    private val shelve: (Collection<Change>, String) -> ShelvedChangeList = { changes, name ->
        ShelveChangesManager.getInstance(project).shelveChanges(changes, name, false)
    },
) {

    /** One written shelf: the change list it came from ([listId], [listName]) and the shelved [files]. */
    class Shelf(val name: String, val list: ShelvedChangeList, val listId: String, val files: List<FilePath>)

    /** The shelves of one Shelve and Switch; empty when no modified file lies under the switched paths. */
    class Handle(val shelves: List<Shelf>)

    /** The result of [shelve]: the [handle], or the [error] that stopped the shelving. */
    data class Shelved(val handle: Handle?, val error: String?)

    /**
     * What Shelve and Switch adds to an action's report: the roots that [failed] because shelving or reverting failed
     * (then no root was updated), and one note per shelf.
     */
    data class Outcome(val failed: List<Pair<String, String>>, val notes: List<String>)

    /**
     * Runs [updates] (the updates of [steps], the roots or folders to switch to [target]) with the modified files under
     * those paths shelved and reverted, and unshelves them afterwards in a non-cancellable `finally`, also after a failed
     * or interrupted update (decisions 10, 13, 17). When shelving fails nothing changes and [updates] does not run; when
     * reverting fails [updates] does not run and the shelves are unshelved at once.
     */
    fun around(target: SwitchTarget, steps: List<BranchSwitcher.Step>, updates: () -> Unit): Outcome {
        val shelved = shelve(steps.map { it.root }, target)
        val handle = shelved.handle ?: return Outcome(steps.map { it.name to "could not shelve: ${shelved.error}" }, emptyList())
        val revertError = try {
            revert(handle)
        } catch (e: Throwable) {
            restoreNonCancellable(handle)
            throw e
        }
        if (revertError != null) {
            val notes = restoreNonCancellable(handle)
            return Outcome(steps.map { it.name to "could not revert the shelved files: $revertError" }, notes)
        }
        var notes = emptyList<String>()
        try {
            updates()
        } finally {
            notes = restoreNonCancellable(handle)
        }
        return Outcome(emptyList(), notes)
    }

    /** [restore] in a non-cancellable section, so that a cancel cannot leave the edits on the shelf (decision 17). */
    private fun restoreNonCancellable(handle: Handle): List<String> {
        var notes = emptyList<String>()
        ProgressManager.getInstance().executeNonCancelableSection { notes = restore(handle) }
        return notes
    }

    /**
     * Shelves the modified files under [paths], one shelf per change list named `LibreCVS: before <verb> to <target>`
     * (with ` (<list name>)` when more than one list has such files, decision 11). Nothing in the working copy changes.
     */
    fun shelve(paths: List<Path>, target: SwitchTarget): Shelved {
        val byList = LocalChanges.changes(project, paths)
            .mapValues { (_, changes) -> changes.filter { it.type == Change.Type.MODIFICATION } }
            .filterValues { it.isNotEmpty() }
        val base = "LibreCVS: before ${target.verb.lowercase()} to ${target.text}"
        val shelves = ArrayList<Shelf>()
        return try {
            for ((list, changes) in byList) {
                val name = if (byList.size > 1) "$base (${list.name})" else base
                val files = changes.mapNotNull { it.afterRevision?.file }
                shelves += Shelf(name, shelve(changes, name), list.id, files)
            }
            Shelved(Handle(shelves), null)
        } catch (e: Exception) {
            if (e is ControlFlowException) throw e
            LOG.warn("Could not shelve the changes before a switch to ${target.text}", e)
            Shelved(null, e.message ?: e.toString())
        }
    }

    /**
     * Returns the shelved files of [handle] to their base revisions on the calling thread (OpenCVS's restore handler,
     * synchronous, so that no update races it, decision 4) and reloads them; the CVS error, or null.
     */
    fun revert(handle: Handle): String? {
        val files = handle.shelves.flatMap { it.files }.distinct()
        if (files.isEmpty()) return null
        val error = try {
            CvsRunner.run(project, CommandCvsHandler.createRestoreFilesHandler(files.toTypedArray(), CvsConfiguration.getInstance(project)))
        } catch (e: Exception) {
            if (e is ControlFlowException) throw e
            e.message ?: e.toString()
        }
        files.mapNotNull { it.parentPath?.ioFile?.toPath() }.distinct().forEach { CvsRunner.refresh(project, it) }
        return error
    }

    /**
     * Unshelves every shelf of [handle] into the change list it came from (the default list when that list is gone,
     * decision 6) and returns one report note per shelf (decision 11). What cannot be applied stays on the shelf.
     */
    fun restore(handle: Handle): List<String> {
        val manager = ShelveChangesManager.getInstance(project)
        val lists = ChangeListManager.getInstance(project)
        return handle.shelves.map { shelf ->
            val status = try {
                val target = lists.getChangeList(shelf.listId) ?: lists.defaultChangeList
                manager.unshelveChangeList(shelf.list, null, null, target, false, true, false, "Shelved", "After switch", true)
            } catch (e: Exception) {
                if (e is ControlFlowException) throw e
                LOG.warn("Could not unshelve '${shelf.name}'", e)
                null
            }
            if (status == ApplyPatchStatus.SUCCESS || status == ApplyPatchStatus.ALREADY_APPLIED) {
                "Shelved as '${shelf.name}': restored"
            } else {
                "Shelved as '${shelf.name}': not every edit could be restored; the rest stays on the shelf"
            }
        }
    }
}
