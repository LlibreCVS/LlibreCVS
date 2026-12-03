package by.devlab.cvs.changeset

import by.devlab.cvs.branches.BranchOperations
import by.devlab.cvs.branches.BranchPrompts
import by.devlab.cvs.branches.BranchStateService
import by.devlab.cvs.changeset.ChangesetJoins.Direction
import by.devlab.cvs.tagging.PutOnTagAction
import by.devlab.cvs.update.UpdateToChangesetAction
import com.intellij.cvsSupport2.changeBrowser.CvsChangeList
import com.intellij.notification.NotificationGroupManager
import com.intellij.notification.NotificationType
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.vcs.VcsDataKeys

/**
 * "Merge This Changeset into Current" or "Undo This Changeset" in the Repository view (single-changeset-merge design
 * decision 12): merges or undoes one trunk changeset in every project root on its repository, in the background.
 */
abstract class ChangesetMergeAction(
    private val direction: Direction,
    private val prompts: BranchPrompts,
) : DumbAwareAction() {

    override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.BGT

    /** Shown for a CVS changeset selection; enabled for one trunk changeset while no branch operation runs. */
    override fun update(e: AnActionEvent) {
        val project = e.project
        val lists = e.getData(VcsDataKeys.CHANGE_LISTS)
        e.presentation.isVisible = project != null && !lists.isNullOrEmpty() && lists.all { it is CvsChangeList }
        e.presentation.isEnabled = e.presentation.isVisible && selected(e) != null &&
            !BranchOperations.getInstance(project!!).isRunning
    }

    override fun actionPerformed(e: AnActionEvent) {
        val project = e.project ?: return
        val changeset = selected(e) ?: return
        val roots = BranchStateService.getInstance(project).roots().map { it.path }
            .filter { UpdateToChangesetAction.sameRepository(it, changeset) }
        if (roots.isEmpty()) {
            NotificationGroupManager.getInstance().getNotificationGroup("LibreCVS")
                .createNotification(
                    ChangesetMerger.title(changeset, direction),
                    "No CVS working copy of the project uses the repository of this changeset; nothing was changed.",
                    NotificationType.WARNING,
                )
                .notify(project)
            return
        }
        ChangesetMerger(project, prompts).start(changeset, direction, roots)
    }

    /** The one selected CVS changeset, if every file revision of it is on the trunk (as for Update to This Changeset). */
    private fun selected(e: AnActionEvent): CvsChangeList? {
        val changeset = e.getData(VcsDataKeys.CHANGE_LISTS)?.singleOrNull() as? CvsChangeList ?: return null
        return changeset.takeIf { it.fileRevisions.isNotEmpty() && it.fileRevisions.all { revision -> PutOnTagAction.isTrunk(revision.number()) } }
    }
}

/** "Merge This Changeset into Current": brings the changeset's changes into the working copies. */
class MergeChangesetAction(prompts: BranchPrompts = BranchPrompts.UI) : ChangesetMergeAction(Direction.MERGE, prompts)

/** "Undo This Changeset": takes the changeset's changes out of the working copies. */
class UndoChangesetAction(prompts: BranchPrompts = BranchPrompts.UI) : ChangesetMergeAction(Direction.UNDO, prompts)
