package by.devlab.cvs.branches

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.vcs.changes.Change
import com.intellij.openapi.vcs.changes.ChangeListManager
import com.intellij.openapi.vcs.changes.LocalChangeList
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VfsUtil
import com.intellij.vcsUtil.VcsUtil
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes

private val LOG = logger<LocalChanges>()

/** The IDE's change list as the branch actions read it: locally, without contacting the server (design decision 8). */
internal object LocalChanges {

    /** How long a check waits for the change list to take in the disk state; tests shorten it. */
    @Volatile
    internal var wait: Duration = 2.minutes

    /**
     * What the change list showed for some roots: the changed [files] of each (absolute paths, distinct), and whether it
     * had taken in their disk state within [wait] ([complete]); an incomplete snapshot may lack changed files.
     */
    data class Snapshot(val files: Map<Path, List<Path>>, val complete: Boolean)

    /**
     * The changed files of each of [roots] from the IDE's change list after it took in the current disk state, or after
     * [wait] ran out (local-changes-check). The open documents are saved and the outermost of the roots are reloaded
     * from disk; the VFS events of that reload mark the changed files dirty, so the change list rescans only those, not
     * the whole roots. Without [reload] nothing is reloaded: a caller that already reloaded what changed (an update
     * that reloaded what it touched, targeted-post-update-refresh) skips the walk over the roots. Call it off the UI
     * thread.
     */
    fun read(project: Project, roots: List<Path>, reload: Boolean = true): Snapshot {
        if (roots.isEmpty()) return Snapshot(emptyMap(), complete = true)
        val save = { FileDocumentManager.getInstance().saveAllDocuments() }
        val application = ApplicationManager.getApplication()
        if (application.isDispatchThread) save() else application.invokeAndWait(save)
        if (reload) ProgressManager.getInstance().executeNonCancelableSection {
            val dirs = outermost(roots).mapNotNull { LocalFileSystem.getInstance().refreshAndFindFileByNioFile(it) }
            if (dirs.isNotEmpty()) VfsUtil.markDirtyAndRefresh(false, true, true, *dirs.toTypedArray())
        }
        val manager = ChangeListManager.getInstance(project)
        val complete = await(manager)
        val files = roots.associateWith { root ->
            manager.getChangesIn(VcsUtil.getFilePath(root.toFile(), true))
                .mapNotNull { file(it) }
                .distinct()
        }
        return Snapshot(files, complete)
    }

    /** The changed files of each of [roots], as [read] finds them. Call it off the UI thread. */
    fun files(project: Project, roots: List<Path>): Map<Path, List<Path>> = read(project, roots).files

    /** [paths] without those inside another of them, absolute and normalized. */
    internal fun outermost(paths: List<Path>): List<Path> {
        val normalized = paths.map { it.toAbsolutePath().normalize() }.distinct().sortedBy { it.nameCount }
        val kept = ArrayList<Path>()
        for (path in normalized) if (kept.none { path.startsWith(it) }) kept.add(path)
        return kept
    }

    /**
     * The changes whose file lies under one of [paths] (roots, or folders of them), grouped by the IDE change list that
     * holds them, after the change list took in the current disk state (shelve-and-switch decision 12); lists without
     * such changes are left out. Call it off the UI thread.
     */
    fun changes(project: Project, paths: List<Path>): Map<LocalChangeList, List<Change>> {
        if (paths.isEmpty()) return emptyMap()
        val manager = updated(project, paths)
        val scope = paths.map { it.toAbsolutePath().normalize() }
        return manager.changeLists
            .associateWith { list -> list.changes.filter { change -> file(change)?.let { file -> scope.any(file::startsWith) } == true } }
            .filterValues { it.isNotEmpty() }
    }

    /**
     * The change list manager after it took in the current disk state of [paths], each reloaded and marked dirty as a
     * whole (for the shelf, which must see every change). Call it off the UI thread.
     */
    fun updated(project: Project, paths: List<Path>): ChangeListManager {
        val manager = ChangeListManager.getInstance(project)
        paths.forEach { CvsRunner.refresh(project, it) }
        await(manager)
        return manager
    }

    /**
     * Whether [manager] finished an update within [wait] and is not frozen: a frozen change list (another VCS operation
     * runs) answers at once without taking in the disk state. A timeout is logged.
     */
    private fun await(manager: ChangeListManager): Boolean {
        val updated = CountDownLatch(1)
        manager.invokeAfterUpdate(false) { updated.countDown() }
        val done = updated.await(wait.inWholeMilliseconds, TimeUnit.MILLISECONDS) && manager.isFreezed == null
        if (!done) LOG.warn("The change list did not update within $wait or is frozen; counting what it has")
        return done
    }

    /** The absolute, normalized path of [change]'s file. */
    private fun file(change: Change): Path? =
        (change.afterRevision ?: change.beforeRevision)?.file?.ioFile?.toPath()?.toAbsolutePath()?.normalize()
}
