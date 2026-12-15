package by.devlab.cvs

import com.intellij.cvsSupport2.checkinProject.CvsRollbackEnvironment
import com.intellij.cvsSupport2.errorHandling.CvsException
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.WriteAction
import com.intellij.openapi.vcs.VcsException
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.testFramework.junit5.TestApplication
import com.intellij.testFramework.junit5.fixture.moduleFixture
import com.intellij.testFramework.junit5.fixture.projectFixture
import com.intellij.testFramework.junit5.fixture.tempPathFixture
import com.intellij.vcsUtil.VcsUtil
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.RegisterExtension
import org.netbeans.lib.cvsclient.connection.AuthenticationException
import java.net.SocketTimeoutException
import java.nio.file.Files
import java.nio.file.Path

/**
 * Capability cvs-operations, requirements "Rollback restores a modified file from Local History" and "A failed
 * repository restore names its cause". The working copy is checked out from the throwaway server into the content
 * root of the project's module, because Local History keeps content only for files of a project.
 */
@TestApplication
class RollbackLocalRestoreTest {

    companion object {
        @JvmField
        @RegisterExtension
        val session = CvsTestSession()
    }

    private val projectPath = tempPathFixture()
    private val project = projectFixture(projectPath, openAfterCreation = true)
    private val module = project.moduleFixture(projectPath, addPathToSourceRoot = true)

    private fun checkedOutFile(moduleName: String): Path {
        module.get()
        val seed = session.newDirectory("$moduleName-seed")
        TestData.write(seed.resolve("page.txt"), "base\n".toByteArray())
        session.importModule("alice", seed, moduleName)
        val copy = session.checkout("alice", moduleName, projectPath.get())
        session.mapToCvs(project.get(), copy)
        return copy.resolve("page.txt")
    }

    @Test
    @DisplayName("Rollback of a file edited in the IDE needs no server")
    fun rollbackOfAFileEditedInTheIdeNeedsNoServer() {
        val file = checkedOutFile("rollback-local")
        val checkedOutTime = Files.getLastModifiedTime(file).toMillis()
        val virtualFile = LocalFileSystem.getInstance().refreshAndFindFileByNioFile(file)!!
        virtualFile.contentsToByteArray()
        // The edit must not be saved in the second of the checked-out time stamp: that is the ambiguous case below.
        while (System.currentTimeMillis() < checkedOutTime + 2000) Thread.sleep(100)
        editInIde(virtualFile, "edited in the IDE\n")
        assertEquals("edited in the IDE\n", TestData.text(file, Charsets.UTF_8))

        val errors = mutableListOf<VcsException>()
        val local = CvsRollbackEnvironment.restoreLocally(project.get(), VcsUtil.getFilePath(file.toFile(), false), errors)

        assertTrue(errors.isEmpty(), "rollback errors: ${errors.map { it.message }}")
        assertTrue(local, "a repository restore would be queued")
        assertEquals("base\n", TestData.text(file, Charsets.UTF_8))
        assertEquals(checkedOutTime / 1000, Files.getLastModifiedTime(file).toMillis() / 1000)
    }

    @Test
    @DisplayName("Rollback with two contents for the Entries time stamp asks the server")
    fun rollbackWithTwoContentsForTheEntriesTimeStampAsksTheServer() {
        val file = checkedOutFile("rollback-ambiguous")
        val checkedOutTime = Files.getLastModifiedTime(file)
        val virtualFile = LocalFileSystem.getInstance().refreshAndFindFileByNioFile(file)!!
        virtualFile.contentsToByteArray()
        editInIde(virtualFile, "first edit\n")
        // The first edit gets the time stamp of the checkout, as an edit saved within the same second would.
        Files.setLastModifiedTime(file, checkedOutTime)
        virtualFile.refresh(false, false)
        editInIde(virtualFile, "second edit\n")

        val errors = mutableListOf<VcsException>()
        val local = CvsRollbackEnvironment.restoreLocally(project.get(), VcsUtil.getFilePath(file.toFile(), false), errors)

        assertTrue(errors.isEmpty(), "rollback errors: ${errors.map { it.message }}")
        assertFalse(local, "no repository restore would be queued")
        assertEquals("second edit\n", TestData.text(file, Charsets.UTF_8))
    }

    private fun editInIde(file: VirtualFile, text: String) {
        ApplicationManager.getApplication().invokeAndWait {
            WriteAction.run<Throwable> { file.setBinaryContent(text.toByteArray()) }
        }
    }

    @Test
    @DisplayName("Rollback without a local copy asks the server")
    fun rollbackWithoutALocalCopyAsksTheServer() {
        val file = checkedOutFile("rollback-remote")
        // Edited outside the IDE before the IDE ever read the file: Local History has nothing of it.
        Files.write(file, "edited outside\n".toByteArray())
        LocalFileSystem.getInstance().refreshAndFindFileByNioFile(file)!!.refresh(false, false)

        val errors = mutableListOf<VcsException>()
        val local = CvsRollbackEnvironment.restoreLocally(project.get(), VcsUtil.getFilePath(file.toFile(), false), errors)

        assertTrue(errors.isEmpty(), "rollback errors: ${errors.map { it.message }}")
        assertFalse(local, "no repository restore would be queued")
        assertEquals("edited outside\n", TestData.text(file, Charsets.UTF_8))
    }

    @Test
    @DisplayName("Connection failure tells the user what to do")
    fun connectionFailureTellsTheUserWhatToDo() {
        val cause = AuthenticationException(
            "Timeout while trying to connect to host: cvs.example.org", SocketTimeoutException("Connect timed out"))
        val text = CvsRollbackEnvironment.restoreFailureText(listOf(CvsException(cause, ":pserver:alice@cvs.example.org:/cvs")))

        assertTrue("Timeout while trying to connect to host: cvs.example.org" in text, text)
        assertTrue("Check the network or VPN" in text, text)
        assertTrue("10 s" in text, text)
        assertFalse("log" in text, text)
    }

    @Test
    @DisplayName("Other failure shows the server text")
    fun otherFailureShowsTheServerText() {
        val text = CvsRollbackEnvironment.restoreFailureText(
            listOf(VcsException("cvs update: no such tag"), VcsException("cvs [update aborted]: correct above errors first")))

        assertTrue("cvs update: no such tag" in text, text)
        assertTrue("1 more" in text, text)
        assertFalse("Check the network" in text, text)
        assertFalse("log" in text, text)
    }
}
