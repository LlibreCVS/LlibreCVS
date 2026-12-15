package by.devlab.cvs.errors

import com.intellij.cvsSupport2.CvsUtil
import com.intellij.cvsSupport2.config.ui.Cvs2SettingsEditPanel
import com.intellij.cvsSupport2.connections.CvsRootException
import com.intellij.cvsSupport2.cvsExecution.ModalityContext
import com.intellij.cvsSupport2.cvshandlers.CvsHandler
import com.intellij.cvsSupport2.cvshandlers.FileSetToBeUpdated
import com.intellij.cvsSupport2.cvsoperations.cvsTagOrBranch.TagsHelper
import com.intellij.cvsSupport2.errorHandling.CvsException
import com.intellij.cvsSupport2.ui.experts.SelectCvsElementStep
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.ui.TestDialog
import com.intellij.openapi.ui.TestDialogManager
import com.intellij.openapi.vcs.VcsException
import com.intellij.testFramework.junit5.TestApplication
import com.intellij.util.ThreeState
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.netbeans.lib.cvsclient.connection.AuthenticationException
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.nio.file.AccessDeniedException

/**
 * Capability error-reporting, requirements "An unusable CVS root is named with the form to enter" and "Error dialogs
 * outside the executor are user-oriented": what the dialogs of the wizards, the settings and the actions show. The
 * dialog is replaced by a recorder of (title, text); the failures are built by hand, nothing connects to a server.
 */
@TestApplication
class CvsErrorDialogsTest {

    private val root = ":pserver:alice@cvs.example.org:/cvs"
    private val shown = mutableListOf<Pair<String, String>>()
    private val defaultDialog = CvsErrorDialogs.showDialog

    @BeforeEach
    fun recordDialogs() {
        CvsErrorDialogs.showDialog = { _, text, title -> shown += title to text }
    }

    @AfterEach
    fun restoreDialogs() {
        CvsErrorDialogs.showDialog = defaultDialog
    }

    private fun onEdt(action: () -> Unit) = ApplicationManager.getApplication().invokeAndWait(action)

    @Test
    @DisplayName("Invalid root dialog shows the user-oriented text")
    fun invalidRootDialogShowsTheUserOrientedText() {
        val cvsRoot = ":pservr:alice@cvs.example.org:/cvs"

        onEdt { CvsRootException("Invalid CVS root: \n$cvsRoot", CvsRootException.Reason.METHOD, cvsRoot).show() }

        assertEquals(
            listOf(
                "Invalid CVS Root" to "The CVS root :pservr:alice@cvs.example.org:/cvs is not valid: the connection method " +
                    "is missing or not supported. Use :pserver:, :ext: or :ssh:, for example " +
                    ":pserver:user@host:/path/to/repository.",
            ),
            shown,
        )
    }

    @Test
    @DisplayName("Wizard login failure is shown")
    fun wizardLoginFailureIsShown() {
        val failure = CvsException(AuthenticationException("Unknown host", UnknownHostException("cvs.example.org")), root)

        var reported = false
        onEdt { reported = SelectCvsElementStep.reportLoginFailure(failure) }

        assertTrue(reported)
        val (title, text) = shown.single()
        assertEquals("CVS Login", title)
        assertTrue(text.startsWith("The CVS server name cvs.example.org is not known."), text)

        // Review focus: a login that left no error (the next attempt after a failed one) shows nothing.
        shown.clear()
        onEdt { reported = SelectCvsElementStep.reportLoginFailure(null) }
        assertFalse(reported)
        assertEquals(emptyList<Pair<String, String>>(), shown)
    }

    @Test
    @DisplayName("Cancelled wizard login stays silent")
    fun cancelledWizardLoginStaysSilent() {
        var reported = true
        onEdt { reported = SelectCvsElementStep.reportLoginFailure(CvsException("Authentication canceled", root)) }

        assertFalse(reported)
        assertEquals(emptyList<Pair<String, String>>(), shown)
    }

    @Test
    @DisplayName("Repository tree failure is user-oriented")
    fun repositoryTreeFailureIsUserOriented() {
        onEdt { SelectCvsElementStep.showTreeError(VcsException("cvs server: cannot find module `x'")) }

        assertEquals(listOf("CVS Error" to "The CVS server reported: cvs server: cannot find module `x'"), shown)
    }

    /** A command that fails the way a login to a server that refuses the connection does. */
    private inner class RefusedHandler : CvsHandler("Load tags", FileSetToBeUpdated.EMPTY) {
        override fun internalRun(project: Project?, executor: ModalityContext, runInReadAction: Boolean) {
            myErrorMessageProcessor.addError(
                CvsException(AuthenticationException("Connection refused", ConnectException("Connection refused")), root),
            )
        }

        override fun login(project: Project?) = false
        override fun isCanceled() = false
        override fun getFilesToProcessCount() = 0
    }

    @Test
    @DisplayName("Tag chooser failure is reported once")
    fun tagChooserFailureIsReportedOnce() {
        // The executor's own "CVS Error" dialog would come through the platform's test dialog.
        val executorDialogs = mutableListOf<String>()
        val previous = TestDialogManager.setTestDialog(TestDialog { executorDialogs += it; Messages.OK })
        try {
            val failure = assertThrows<VcsException> { TagsHelper.runLoadTags(RefusedHandler(), null) }
            onEdt { TagsHelper.showErrorMessage(failure) }
        } finally {
            TestDialogManager.setTestDialog(previous)
        }

        assertEquals(
            listOf(
                "Select Tag" to "Cannot load tags: Cannot connect to the CVS server cvs.example.org. Check the network or " +
                    "VPN, and the host and port of the CVS root.",
            ),
            shown,
        )
        assertEquals(emptyList<String>(), executorDialogs)
    }

    @Test
    @DisplayName("Restore entry failure names the file")
    fun restoreEntryFailureNamesTheFile() {
        val text = CvsUtil.restoreEntryFailureText("Foo.java", AccessDeniedException("C:\\work\\mod\\CVS\\Entries"))

        assertTrue(text.startsWith("The removal of Foo.java could not be undone. Cannot read or write"), text)
        assertTrue("Entries" in text, text)
    }

    @Test
    @DisplayName("Test Connection failure is user-oriented")
    fun testConnectionFailureIsUserOriented() {
        val failure = AuthenticationException("Timeout while trying to connect to host: cvs.example.org", SocketTimeoutException())

        assertEquals(
            "The CVS server cvs.example.org did not answer in time (the plugin waits at most 10 s for the connection). " +
                "Check the network or VPN and repeat the operation.",
            Cvs2SettingsEditPanel.connectionFailureText(null, failure, root),
        )
        // A login that gave no answer (an interrupted wait) keeps its stock text.
        assertEquals("Login failed", Cvs2SettingsEditPanel.connectionFailureText(ThreeState.NO, null, root))
    }

    @Test
    @DisplayName("Test Connection with a cancelled password prompt says so")
    fun testConnectionWithACancelledPasswordPromptSaysSo() {
        assertEquals(
            "The login to cvs.example.org was cancelled. If the CVS root is now offline, turn offline mode off with " +
                "VCS > CVS > Toggle Offline Mode.",
            Cvs2SettingsEditPanel.connectionFailureText(ThreeState.UNSURE, null, root),
        )
    }
}
