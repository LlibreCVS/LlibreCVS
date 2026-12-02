package by.devlab.cvs

import com.intellij.cvsSupport2.CvsVcs2
import com.intellij.cvsSupport2.actions.AddFileOrDirectoryAction
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.actionSystem.impl.SimpleDataContext
import com.intellij.openapi.vcs.VcsShowConfirmationOption
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.TestActionEvent
import com.intellij.testFramework.junit5.TestApplication
import com.intellij.testFramework.junit5.fixture.projectFixture
import com.intellij.testFramework.junit5.fixture.tempPathFixture
import com.intellij.testFramework.runInEdtAndWait
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.RegisterExtension

/**
 * Capability cvs-operations, requirement "CVS actions act on the files selected in the IDE": the CVS Add action, run
 * through an action event the way a menu runs it, adds the file the event's data selects, against the throwaway server.
 */
@TestApplication
class CvsActionEventTest {

    companion object {
        @JvmField
        @RegisterExtension
        val session = CvsTestSession()
    }

    private val project = projectFixture(tempPathFixture(), openAfterCreation = true)

    @Test
    @DisplayName("Add from the menu adds the selected file")
    fun addFromTheMenuAddsTheSelectedFile() {
        val seed = session.newDirectory("menuadd-seed")
        TestData.write(seed.resolve("a.txt"), "a\n".toByteArray())
        session.importModule("alice", seed, "menuadd")
        val copy = session.checkout("alice", "menuadd", session.newDirectory("menuadd-a"))
        session.mapToCvs(project.get(), copy)
        val entries = copy.resolve("CVS").resolve("Entries")
        val vcs = CvsVcs2.getInstance(project.get())
        val addOptions = vcs.addOptions
        val confirmation = vcs.addConfirmation
        val (previousOptions, previousConfirmation) = addOptions.value to confirmation.value
        // Add without the options dialog, which a headless test cannot answer, and keep the automatic add from
        // adding the new file before the action does.
        addOptions.value = false
        confirmation.value = VcsShowConfirmationOption.Value.DO_NOTHING_SILENTLY
        try {
            TestData.write(copy.resolve("new.txt"), "new\n".toByteArray())
            val file = LocalFileSystem.getInstance().refreshAndFindFileByNioFile(copy.resolve("new.txt"))!!
            // The selection as a project view gives it; the platform's data rules derive the VCS keys from it.
            val data = SimpleDataContext.builder()
                .add(CommonDataKeys.PROJECT, project.get())
                .add(CommonDataKeys.VIRTUAL_FILE_ARRAY, arrayOf(file))
                .build()
            val action = AddFileOrDirectoryAction()
            runInEdtAndWait {
                action.actionPerformed(TestActionEvent.createTestEvent(action, data))
                PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()
            }
            assertTrue(
                "/new.txt/" in TestData.text(entries, Charsets.UTF_8),
                "new.txt was not added: ${TestData.text(entries, Charsets.UTF_8)}",
            )
        } finally {
            addOptions.value = previousOptions
            confirmation.value = previousConfirmation
        }
    }
}
