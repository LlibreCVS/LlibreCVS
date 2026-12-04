package by.devlab.cvs.history

import com.intellij.cvsSupport2.CvsVcs2
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.vcs.AbstractVcsHelper
import com.intellij.openapi.vcs.FilePath
import com.intellij.openapi.vcs.ProjectLevelVcsManager
import com.intellij.openapi.vcs.VcsDataKeys
import com.intellij.openapi.vcs.changes.Change

/**
 * "Show History" in the changed-files tree of a CVS commit (repository-tags design decision 9): opens the standard CVS
 * history of the one selected file, when that file lies inside a CVS root of the project.
 */
class ShowFileHistoryAction : DumbAwareAction() {

    override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.BGT

    override fun update(e: AnActionEvent) {
        val changes = e.getData(VcsDataKeys.SELECTED_CHANGES).orEmpty()
        val vcs = e.getData(VcsDataKeys.VCS)
        val visible = e.project != null && (vcs == null || vcs == CvsVcs2.getKey()) && changes.any { it is TaggedChange }
        e.presentation.isVisible = visible
        e.presentation.isEnabled = visible && target(e) != null
    }

    override fun actionPerformed(e: AnActionEvent) {
        val project = e.project ?: return
        val path = target(e) ?: return
        val cvs = CvsVcs2.getInstance(project)
        val provider = cvs.vcsHistoryProvider ?: return
        AbstractVcsHelper.getInstance(project).showFileHistory(provider, path, cvs)
    }

    /** The local path of the one selected CVS change, if it lies inside a CVS root of the project. */
    private fun target(e: AnActionEvent): FilePath? {
        val project = e.project ?: return null
        val change = e.getData(VcsDataKeys.SELECTED_CHANGES)?.singleOrNull() as? TaggedChange ?: return null
        val path = path(change) ?: return null
        val vcs = ProjectLevelVcsManager.getInstance(project).getVcsFor(path)
        return path.takeIf { vcs?.keyInstanceMethod == CvsVcs2.getKey() }
    }

    private fun path(change: Change): FilePath? = (change.afterRevision ?: change.beforeRevision)?.file
}
