package by.devlab.cvs.errors

import com.intellij.cvsSupport2.cvsExecution.CvsOperationExecutor
import com.intellij.cvsSupport2.cvsExecution.CvsOperationExecutorCallback
import com.intellij.cvsSupport2.cvsExecution.ModalityContext
import com.intellij.cvsSupport2.cvshandlers.CvsHandler
import com.intellij.cvsSupport2.cvshandlers.FileSetToBeUpdated
import com.intellij.cvsSupport2.errorHandling.CvsException
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.ui.TestDialog
import com.intellij.openapi.ui.TestDialogManager
import com.intellij.openapi.vcs.VcsException
import com.intellij.testFramework.junit5.TestApplication
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.netbeans.lib.cvsclient.connection.AuthenticationException
import java.net.SocketTimeoutException

/**
 * Capability error-reporting, requirement "Every CVS command reports its errors in the user-oriented form": the stock
 * executor rewrites the errors of the command it ran. The handler reports the error itself; no server is involved.
 */
@TestApplication
class CvsExecutorErrorsTest {

    private val root = ":pserver:alice@cvs.example.org:/cvs"
    private val userOrientedText = "The CVS server cvs.example.org did not answer in time (the plugin waits at most 10 s " +
        "for the connection). Check the network or VPN and repeat the operation."

    /** A command that fails the way a login that timed out does. */
    private inner class TimedOutHandler : CvsHandler("Test", FileSetToBeUpdated.EMPTY) {
        override fun internalRun(project: Project?, executor: ModalityContext, runInReadAction: Boolean) {
            myErrorMessageProcessor.addError(
                CvsException(
                    AuthenticationException(
                        "Timeout while trying to connect to host: cvs.example.org", SocketTimeoutException("Connect timed out"),
                    ),
                    root,
                ),
            )
        }

        override fun login(project: Project?) = false
        override fun isCanceled() = false
        override fun getFilesToProcessCount() = 0
    }

    private val callback = object : CvsOperationExecutorCallback {
        override fun executionFinished(successfully: Boolean) {}
        override fun executionFinishedSuccessfully() {}
        override fun executeInProgressAfterAction(modalityContext: ModalityContext) {}
    }

    @Test
    @DisplayName("Executor result holds the user-oriented error")
    fun executorResultHoldsTheUserOrientedError() {
        val executor = CvsOperationExecutor(false, null, ModalityState.nonModal())
        executor.setShowErrors(false)

        executor.performActionSync(TimedOutHandler(), callback)

        val error: VcsException = executor.result.errors.first()
        assertEquals(userOrientedText, error.message)
        assertEquals(root, (error as CvsException).cvsRoot)
        assertTrue(generateSequence<Throwable>(error) { it.cause }.any { it is SocketTimeoutException }, "cause chain of $error")
    }

    @Test
    @DisplayName("CVS Error dialog shows the user-oriented text")
    fun cvsErrorDialogShowsTheUserOrientedText() {
        val shown = mutableListOf<String>()
        val previous = TestDialogManager.setTestDialog(TestDialog { shown += it; Messages.OK })
        try {
            CvsOperationExecutor(false, null, ModalityState.nonModal()).performActionSync(TimedOutHandler(), callback)
        }
        finally {
            TestDialogManager.setTestDialog(previous)
        }

        assertEquals(listOf(userOrientedText), shown)
    }
}
