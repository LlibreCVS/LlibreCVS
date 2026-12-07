package by.devlab.cvs.history

import by.devlab.cvs.branches.BranchStateService
import by.devlab.cvs.changeset.ChangesetMerger
import by.devlab.cvs.history.ChangesetFileList.WorkingCopy
import by.devlab.cvs.tagging.WeekTag
import by.devlab.cvs.update.UpdateToChangesetAction
import com.intellij.cvsSupport2.changeBrowser.CvsChangeList
import com.intellij.notification.NotificationGroupManager
import com.intellij.notification.NotificationType
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.ide.CopyPasteManager
import com.intellij.openapi.progress.ProgressIndicator
import com.intellij.openapi.progress.Task
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.text.StringUtil
import com.intellij.openapi.vcs.VcsDataKeys
import java.awt.datatransfer.StringSelection
import java.nio.file.Path

/**
 * "Copy File List" in the Repository view's context menu (repository-tags, requirement "Copy File List of a
 * changeset"): copies the files of one CVS changeset and those whose revision lacks the current week tag, reading the
 * tags of the changeset's modules first when they are not loaded.
 */
class CopyFileListAction(private val weekTag: () -> String = WeekTag::current) : DumbAwareAction() {

    override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.BGT

    /** Shown for a CVS changeset selection (as Update to This Changeset), enabled for exactly one changeset. */
    override fun update(e: AnActionEvent) {
        val lists = e.getData(VcsDataKeys.CHANGE_LISTS)
        e.presentation.isVisible = e.project != null && !lists.isNullOrEmpty() && lists.all { it is CvsChangeList }
        e.presentation.isEnabled = e.presentation.isVisible && lists!!.size == 1
    }

    override fun actionPerformed(e: AnActionEvent) {
        val project = e.project ?: return
        val changeset = e.getData(VcsDataKeys.CHANGE_LISTS)?.singleOrNull() as? CvsChangeList ?: return
        val week = weekTag()
        object : Task.Backgroundable(project, "Copying the file list", true) {
            override fun run(indicator: ProgressIndicator) {
                val failed = loadMissingTags(project, changeset, indicator)
                indicator.checkCanceled()
                val tags = RepositoryTags.getInstance(project).index(changeset.environment.cvsRootAsString)
                val copies = workingCopies(project, changeset)
                val base = project.basePath?.let { real(Path.of(it)) }
                val text = ChangesetFileList.text(changeset.fileRevisions, tags, week) { path ->
                    ChangesetFileList.displayPath(path, copies, base)
                }
                CopyPasteManager.getInstance().setContents(StringSelection(text))
                if (failed.isNotEmpty()) warn(project, failed)
            }
        }.queue()
    }

    /** Reads the tags of each top-level module of the changeset whose tags are not loaded; the modules that failed. */
    private fun loadMissingTags(project: Project, changeset: CvsChangeList, indicator: ProgressIndicator): List<String> {
        val tags = RepositoryTags.getInstance(project)
        val root = changeset.environment.cvsRootAsString
        val missing = changeset.fileRevisions.filterNot { it.removal() }.map { it.path() }
            .filter { tags.index(root)?.covers(it) != true }
            .map { it.trimStart('/').substringBefore('/') }
            .distinct()
        return missing.filter { module ->
            indicator.checkCanceled()
            indicator.text = "Loading the tags of $module"
            !tags.load(changeset.environment, module)
        }
    }

    /** The project's CVS working copies on the changeset's repository with their module paths. */
    private fun workingCopies(project: Project, changeset: CvsChangeList): List<WorkingCopy> =
        BranchStateService.getInstance(project).roots().map { it.path }
            .filter { UpdateToChangesetAction.sameRepository(it, changeset) }
            .mapNotNull { root -> ChangesetMerger.modulePath(root)?.let { WorkingCopy(real(root), it) } }

    private fun warn(project: Project, modules: List<String>) {
        NotificationGroupManager.getInstance().getNotificationGroup("LibreCVS")
            .createNotification(
                "Copy File List",
                StringUtil.escapeXmlEntities(
                    "The tags of ${modules.joinToString(", ")} could not be read: the not-tagged list may be incomplete."
                ),
                NotificationType.WARNING,
            )
            .notify(project)
    }

    /** [path] with its real name (long names, resolved links) when it exists, so that paths of one folder agree. */
    private fun real(path: Path): Path = try {
        path.toRealPath()
    } catch (_: Exception) {
        path.toAbsolutePath().normalize()
    }
}
