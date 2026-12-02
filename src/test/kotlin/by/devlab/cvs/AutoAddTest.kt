package by.devlab.cvs

import com.intellij.cvsSupport2.CvsVcs2
import com.intellij.openapi.application.WriteAction
import com.intellij.openapi.vcs.VcsShowConfirmationOption
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.junit5.TestApplication
import com.intellij.testFramework.junit5.fixture.projectFixture
import com.intellij.testFramework.junit5.fixture.tempPathFixture
import com.intellij.testFramework.runInEdtAndWait
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.RegisterExtension

/**
 * Capability cvs-operations, requirement "Automatic add runs after the write action that created the file": a file
 * created in a mapped working copy outside an IDE command (as the IDE writes its own `.iml` files) is added to CVS by
 * OpenCVS's automatic add only once the write action has ended, against the throwaway server.
 */
@TestApplication
class AutoAddTest {

    companion object {
        @JvmField
        @RegisterExtension
        val session = CvsTestSession()
    }

    private val project = projectFixture(tempPathFixture(), openAfterCreation = true)

    @Test
    @DisplayName("New file is added after the write action that created it")
    fun newFileIsAddedAfterTheWriteActionThatCreatedIt() {
        val seed = session.newDirectory("autoadd-seed")
        TestData.write(seed.resolve("a.txt"), "a\n".toByteArray())
        session.importModule("alice", seed, "autoadd")
        val copy = session.checkout("alice", "autoadd", session.newDirectory("autoadd-a"))
        session.mapToCvs(project.get(), copy)
        val entries = copy.resolve("CVS").resolve("Entries")
        val confirmation = CvsVcs2.getInstance(project.get()).addConfirmation
        val previous = confirmation.value
        // The same automatic add without its dialog, which a headless test cannot answer.
        confirmation.value = VcsShowConfirmationOption.Value.DO_ACTION_SILENTLY
        try {
            val directory = LocalFileSystem.getInstance().refreshAndFindFileByNioFile(copy)!!
            var addedInsideWriteAction: Boolean? = null
            runInEdtAndWait {
                WriteAction.run<Throwable> {
                    directory.createChildData(this, "new.txt")
                    addedInsideWriteAction = "/new.txt/" in TestData.text(entries, Charsets.UTF_8)
                }
                PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()
            }
            assertEquals(false, addedInsideWriteAction, "the automatic add ran inside the write action")
            assertTrue(
                "/new.txt/" in TestData.text(entries, Charsets.UTF_8),
                "new.txt was not added after the write action: ${TestData.text(entries, Charsets.UTF_8)}",
            )
        } finally {
            confirmation.value = previous
        }
    }
}
