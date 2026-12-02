package by.devlab.cvs.branches

import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.project.Project
import com.intellij.openapi.vcs.changes.Change
import com.intellij.openapi.vcs.changes.ChangeListManager
import com.intellij.openapi.vcs.changes.LocalChangeList
import com.intellij.vcsUtil.VcsUtil
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

private val LOG = logger<LocalChanges>()

/** The IDE's change list as the branch actions read it: locally, without contacting the server (design decision 8). */
internal object LocalChanges {

    /**
     * The changed files of each of [roots] (absolute paths, distinct), from the IDE's change list after it took in the
     * current disk state. Call it off the UI thread.
     */
    fun files(project: Project, roots: List<Path>): Map<Path, List<Path>> {
        if (roots.isEmpty()) return emptyMap()
        val manager = updated(project, roots)
        return roots.associateWith { root ->
            manager.getChangesIn(VcsUtil.getFilePath(root.toFile(), true))
                .mapNotNull { file(it) }
                .distinct()
        }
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

    /** The change list manager after it took in the current disk state of [paths]. Call it off the UI thread. */
    fun updated(project: Project, paths: List<Path>): ChangeListManager {
        val manager = ChangeListManager.getInstance(project)
        paths.forEach { CvsRunner.refresh(project, it) }
        val updated = CountDownLatch(1)
        manager.invokeAfterUpdate(false) { updated.countDown() }
        if (!updated.await(2, TimeUnit.MINUTES)) LOG.warn("The change list did not update in time; counting what it has")
        return manager
    }

    /** The absolute, normalized path of [change]'s file. */
    private fun file(change: Change): Path? =
        (change.afterRevision ?: change.beforeRevision)?.file?.ioFile?.toPath()?.toAbsolutePath()?.normalize()
}
