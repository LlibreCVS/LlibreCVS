package by.devlab.cvs.branches

import com.intellij.cvsSupport2.CvsUtil
import com.intellij.cvsSupport2.application.CvsEntriesManager
import com.intellij.cvsSupport2.config.CvsConfiguration
import com.intellij.cvsSupport2.cvshandlers.CommandCvsHandler
import com.intellij.cvsSupport2.cvsstatuses.CvsStatusProvider
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.diagnostic.ControlFlowException
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.diff.impl.patch.ApplyPatchStatus
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.progress.ProcessCanceledException
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.vcs.FilePath
import com.intellij.openapi.vcs.changes.Change
import com.intellij.openapi.vcs.changes.ChangeListManager
import com.intellij.openapi.vcs.changes.shelf.ShelveChangesManager
import com.intellij.openapi.vcs.changes.shelf.ShelvedChangeList
import org.netbeans.lib.cvsclient.admin.Entry
import java.io.IOException
import java.nio.file.Files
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
        shelf(project).shelveChanges(changes, name, false)
    },
) {

    /** One written shelf [name]d [list]: the id of the change list it came from ([listId]) and the shelved [files]. */
    class Shelf(val name: String, val list: ShelvedChangeList, val listId: String, val files: List<FilePath>)

    /** The shelves of one Shelve and Switch; empty when no modified file lies under the switched paths. */
    class Handle(val shelves: List<Shelf>)

    /**
     * The result of [shelve]: the [handle], or the [error] or the cancel ([cancelled]) that stopped the shelving, with
     * one note per shelf written before it that stays on the shelf.
     */
    data class Shelved(val handle: Handle?, val error: String?, val cancelled: Boolean = false, val notes: List<String> = emptyList())

    /**
     * What Shelve and Switch adds to an action's report: the roots that [failed] because shelving or reverting failed
     * (then no root was updated), one note per shelf, and whether a cancel while shelving or reverting ended it before
     * any update ([cancelled]; the edits are then back or named in the notes).
     */
    data class Outcome(val failed: List<Pair<String, String>>, val notes: List<String>, val cancelled: Boolean = false)

    /**
     * Runs [updates] (the updates of [steps], the roots or folders to switch to [target]) with the modified files under
     * those paths shelved and reverted, and unshelves them afterwards in a non-cancellable `finally`, also after a failed
     * or interrupted update (decisions 10, 13, 17). When shelving fails nothing changes and [updates] does not run; when
     * reverting fails [updates] does not run and the shelves are unshelved at once.
     */
    fun around(target: SwitchTarget, steps: List<BranchSwitcher.Step>, updates: () -> Unit): Outcome {
        val shelved = shelve(steps.map { it.root }, target)
        if (shelved.cancelled) return Outcome(emptyList(), shelved.notes, cancelled = true)
        val handle = shelved.handle ?: return Outcome(steps.map { it.name to "could not shelve: ${shelved.error}" }, shelved.notes)
        val revertError = try {
            revert(handle)
        } catch (_: ProcessCanceledException) {
            // A cancel while reverting: the edits come back and the report keeps the notes (shelve-switch-cancel).
            return Outcome(emptyList(), restoreNonCancellable(handle), cancelled = true)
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
        // Unsaved editor text first goes to disk, as Git's smart checkout does: the shelf takes the editor's text, and
        // the revert and the update rewrite the disk, so an unsaved document would later overwrite the switched file.
        ApplicationManager.getApplication().invokeAndWait { FileDocumentManager.getInstance().saveAllDocuments() }
        val byList = LocalChanges.changes(project, paths)
            // Only modified files (decision 16); the CVS change provider also lists the directory of a removed file.
            .mapValues { (_, changes) -> changes.filter { it.type == Change.Type.MODIFICATION && it.afterRevision?.file?.isDirectory == false } }
            .filterValues { it.isNotEmpty() }
        val base = "LibreCVS: before ${target.verb.lowercase()} to ${target.text}"
        val shelves = ArrayList<Shelf>()
        // The disk content of each shelved file when its shelf was written: a shelf is taken back only while it holds.
        val held = HashMap<FilePath, ByteArray?>()
        return try {
            for ((list, changes) in byList) {
                val name = if (byList.size > 1) "$base (${list.name})" else base
                val files = changes.mapNotNull { it.afterRevision?.file }
                files.forEach { held[it] = content(it) }
                shelves += Shelf(name, shelve(changes, name), list.id, files)
            }
            Shelved(Handle(shelves), null)
        } catch (_: ProcessCanceledException) {
            // A cancel while shelving changes nothing, like a failure (shelve-switch-cancel).
            Shelved(null, null, cancelled = true, notes = takeBack(shelves, held))
        } catch (e: Exception) {
            if (e is ControlFlowException) throw e
            LOG.warn("Could not shelve the changes before a switch to ${target.text}", e)
            Shelved(null, e.message ?: e.toString(), notes = takeBack(shelves, held))
        }
    }

    /**
     * Takes the [shelves] written before a failure or a cancel off the shelf again (decision 10): a shelf whose files
     * all still hold the content they had when it was written ([held]) is unshelved, which finds the edits in place
     * and recycles it, so nothing is left behind. Any other shelf stays, and its note (returned) says to unshelve it.
     */
    private fun takeBack(shelves: List<Shelf>, held: Map<FilePath, ByteArray?>): List<String> {
        val (intact, changed) = shelves.partition { shelf ->
            shelf.files.all { file -> held[file]?.let { before -> content(file)?.contentEquals(before) } == true }
        }
        if (intact.isNotEmpty()) restoreNonCancellable(Handle(intact))
        return changed.map { "Shelved as '${it.name}': $KEPT" }
    }

    /** The disk content of [file], or null when it cannot be read. */
    private fun content(file: FilePath): ByteArray? =
        try {
            Files.readAllBytes(file.ioFile.toPath())
        } catch (_: IOException) {
            null
        }

    /**
     * Returns the shelved files of [handle] to their base revisions on the calling thread (OpenCVS's restore handler,
     * synchronous, so that no update races it, decision 4) and reloads them; the CVS error, or null.
     */
    fun revert(handle: Handle): String? {
        val files = handle.shelves.flatMap { it.files }.distinct()
        if (files.isEmpty()) return null
        // Reloaded also after a cancel, so that the restore that follows sees the disk (shelve-switch-cancel).
        try {
            return try {
                CvsRunner.run(project, CommandCvsHandler.createRestoreFilesHandler(files.toTypedArray(), CvsConfiguration.getInstance(project)))
            } catch (e: Exception) {
                if (e is ControlFlowException) throw e
                e.message ?: e.toString()
            }
        } finally {
            files.mapNotNull { it.parentPath?.ioFile?.toPath() }.distinct().forEach { CvsRunner.refresh(project, it) }
        }
    }

    /**
     * Unshelves every shelf of [handle] into the change list it came from (the default list when that list is gone,
     * decision 6) and returns one report note per shelf (decision 11). What cannot be applied stays on the shelf.
     */
    fun restore(handle: Handle): List<String> {
        val manager = shelf(project)
        val lists = ChangeListManager.getInstance(project)
        val files = handle.shelves.flatMap { it.files }.distinct()
        val before = files.associateWith { it.ioFile.lastModified() }
        val notes = handle.shelves.map { shelf ->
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
        // What follows only tidies up after the unshelve; a failure in it must not cost the report its notes.
        try {
            saveDocuments(files)
            files.filter { it.ioFile.lastModified() != before[it] }.forEach(::markModified)
            // The unshelve moves its changes into the target list only once the change list sees them; the files became
            // modified for CVS just now, so they are moved here after the change list took them in (decision 6).
            val updated = LocalChanges.updated(project, files.mapNotNull { it.parentPath?.ioFile?.toPath() }.distinct())
            for (shelf in handle.shelves) {
                val target = updated.getChangeList(shelf.listId) ?: updated.defaultChangeList
                val changes = shelf.files.mapNotNull { file -> file.virtualFile?.let(updated::getChange) }
                    .filter { updated.getChangeList(it)?.id != target.id }
                if (changes.isNotEmpty()) updated.moveChangesTo(target, *changes.toTypedArray())
            }
        } catch (e: Exception) {
            if (e is ControlFlowException) throw e
            LOG.warn("Could not finish restoring the shelved files", e)
        }
        return notes
    }

    companion object {
        /** The note of a shelf a cancel or failure left on the shelf because its files changed (shelve-switch-cancel). */
        const val KEPT = "kept on the shelf; unshelve it to restore the edits"
    }

    /** Writes the open documents of [files] to disk: the unshelve may have applied an edit to a document only. */
    private fun saveDocuments(files: List<FilePath>) {
        ApplicationManager.getApplication().invokeAndWait {
            val documents = FileDocumentManager.getInstance()
            for (file in files) {
                val document = file.virtualFile?.let(documents::getCachedDocument) ?: continue
                if (documents.isDocumentUnsaved(document)) documents.saveDocument(document)
            }
        }
    }

    /**
     * Makes CVS see the [file] the unshelve wrote as modified (decision 18): the update wrote it a moment ago and CVS
     * takes a file whose time is within seconds of its `CVS/Entries` time for unchanged, so the entry gets a time that
     * differs from the file's, as OpenCVS does when it resolves a conflict.
     */
    private fun markModified(file: FilePath) {
        val io = file.ioFile
        val parent = file.virtualFileParent ?: return
        val entries = CvsEntriesManager.getInstance()
        // Read from disk: the cached entry may still be the one from before the update.
        entries.clearCachedEntriesFor(parent)
        val entry = entries.getEntryFor(parent, io.name) ?: return
        if (entry.isAddedFile || entry.isRemoved || entry.isResultOfMerge) return
        val changed = Entry.createEntryForLine(entry.toString())
        changed.setConflict(CvsUtil.formatDate(CvsStatusProvider.createDateDiffersTo(io.lastModified())))
        try {
            CvsUtil.saveEntryForFile(io, changed)
        } catch (e: IOException) {
            LOG.warn("Could not mark $io as modified", e)
        }
        entries.clearCachedEntriesFor(parent)
    }
}

/**
 * The project's shelf manager, looked up as a service: `ShelveChangesManager.getInstance` is a Kotlin companion method
 * in 2026.3 and a static Java method in 2026.1 and 2026.2, so a call compiled against one fails on the other.
 */
private fun shelf(project: Project): ShelveChangesManager = project.getService(ShelveChangesManager::class.java)
