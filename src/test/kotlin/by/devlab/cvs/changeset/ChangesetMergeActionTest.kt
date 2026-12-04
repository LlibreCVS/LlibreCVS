package by.devlab.cvs.changeset

import by.devlab.cvs.CvsTestSession
import by.devlab.cvs.TestData
import by.devlab.cvs.branches.BranchFixtures.refreshed
import by.devlab.cvs.branches.BranchOperations
import com.intellij.cvsSupport2.changeBrowser.CvsChangeList
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.actionSystem.DefaultActionGroup
import com.intellij.openapi.actionSystem.impl.SimpleDataContext
import com.intellij.openapi.vcs.VcsDataKeys
import com.intellij.openapi.vcs.versionBrowser.CommittedChangeList
import com.intellij.testFramework.TestActionEvent
import com.intellij.testFramework.junit5.TestApplication
import com.intellij.testFramework.junit5.fixture.projectFixture
import com.intellij.testFramework.junit5.fixture.tempPathFixture
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.RegisterExtension
import java.nio.file.Path

/**
 * Capability changeset-merge, requirement "Merge and Undo of a changeset are offered for one changeset"
 * (single-changeset-merge design decision 12, branch-changeset-merge design decision 5): both actions against
 * changesets loaded from the throwaway server.
 */
@TestApplication
class ChangesetMergeActionTest {

    companion object {
        @JvmField
        @RegisterExtension
        val session = CvsTestSession()

        const val ONE = "one.txt"
    }

    private val project = projectFixture(tempPathFixture(), openAfterCreation = true)

    @Test
    @DisplayName(
        "Merge and Undo enabled for a trunk changeset; Merge and Undo enabled for a branch changeset; " +
            "Merge and Undo disabled for two changesets; Merge and Undo disabled during a branch operation"
    )
    fun mergeAndUndoEnablement() {
        val root = root("enablement")
        val module = root.fileName.toString()
        edit(root, "one, first\n", "first edit")
        edit(root, "one, second\n", "second edit")
        session.branch(module, "BR")
        val branch = session.checkout("alice", module, session.newDirectory("$module-br"), tag = "BR")
        session.mapToCvs(project.get(), branch)
        edit(branch, "one on the branch\n", "branch edit")
        val first = changeset(root, "first edit")

        scenario("Merge and Undo enabled for a trunk changeset") {
            assertEquals(listOf(true, true), enabled(first))
        }
        scenario("Merge and Undo enabled for a branch changeset") {
            assertEquals(listOf(true, true), enabled(changeset(branch, "branch edit")))
        }
        scenario("Merge and Undo disabled for two changesets") {
            assertEquals(listOf(false, false), enabled(first, changeset(root, "second edit")))
        }
        scenario("Merge and Undo disabled during a branch operation") {
            val operations = BranchOperations.getInstance(project.get())
            check(operations.tryStart()) { "another branch operation runs" }
            try {
                assertEquals(listOf(false, false), enabled(first))
            } finally {
                operations.finish()
            }
        }
    }

    @Test
    @DisplayName("Merge and Undo follow Update to This Changeset")
    fun mergeAndUndoFollowUpdateToThisChangeset() {
        val manager = ActionManager.getInstance()
        assertEquals(MergeChangesetAction::class.java, manager.getAction("LibreCVS.MergeChangeset")?.javaClass)
        assertEquals(UndoChangesetAction::class.java, manager.getAction("LibreCVS.UndoChangeset")?.javaClass)
        for (group in listOf("CommittedChangesToolbar", "ChangesViewPopupMenu")) {
            val ids = (manager.getAction(group) as DefaultActionGroup).getChildActionsOrStubs().map(manager::getId)
            val update = ids.indexOf("LibreCVS.UpdateToChangeset")
            assertEquals(listOf("LibreCVS.MergeChangeset", "LibreCVS.UndoChangeset"), ids.subList(update + 1, update + 3), group)
        }
    }

    /** Module `<prefix>-m` with [ONE], checked out as alice and mapped to CVS. */
    private fun root(prefix: String): Path {
        val module = "$prefix-m"
        val seed = session.newDirectory("$module-seed")
        TestData.write(seed.resolve(ONE), "one\n".toByteArray())
        session.importModule("alice", seed, module)
        val root = session.checkout("alice", module, session.newDirectory("$prefix-wc"))
        session.mapToCvs(project.get(), root)
        return root
    }

    private fun edit(root: Path, content: String, message: String) {
        TestData.edit(root.resolve(ONE), content.toByteArray())
        session.commit(project.get(), listOf(root.resolve(ONE)), message)
    }

    private fun changeset(root: Path, message: String): CvsChangeList =
        session.changesets(project.get(), root).single { it.comment.trim() == message }

    /** Whether Merge and Undo are enabled with [changesets] selected, after the root states were refreshed. */
    private fun enabled(vararg changesets: CommittedChangeList): List<Boolean> {
        refreshed(project.get())
        return listOf<AnAction>(MergeChangesetAction(), UndoChangesetAction()).map { action ->
            val event = TestActionEvent.createTestEvent(action, context(*changesets))
            action.update(event)
            event.presentation.isEnabled
        }
    }

    private fun context(vararg changesets: CommittedChangeList) = SimpleDataContext.builder()
        .add(CommonDataKeys.PROJECT, project.get())
        .add(VcsDataKeys.CHANGE_LISTS, arrayOf(*changesets))
        .build()

    /** Runs the checks of [name], naming that scenario in any failure (test-diet-changesets design decision 5). */
    private fun scenario(name: String, checks: () -> Unit) {
        try {
            checks()
        } catch (e: Throwable) {
            throw AssertionError("$name: ${e.message}", e)
        }
    }
}
