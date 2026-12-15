package by.devlab.cvs.errors

import by.devlab.cvs.branches.BranchFixtures
import com.intellij.cvsSupport2.actions.BrowseCvsRepositoryAction
import com.intellij.cvsSupport2.errorHandling.CvsException
import com.intellij.notification.NotificationType
import com.intellij.testFramework.junit5.TestApplication
import com.intellij.testFramework.junit5.fixture.projectFixture
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.netbeans.lib.cvsclient.connection.AuthenticationException
import java.net.UnknownHostException

/**
 * Capability error-reporting, requirement "Error notifications offer Show Details and Retry": what Browse CVS
 * Repository shows for a failed login. The failure is built by hand; nothing connects to a server.
 */
@TestApplication
class CvsErrorNotifierTest {

    private val project = projectFixture()

    @Test
    @DisplayName("Browse CVS Repository failure is user-oriented")
    fun browseCvsRepositoryFailureIsUserOriented() {
        val failure = CvsException(
            AuthenticationException("Unknown host: cvs.example.org", UnknownHostException("cvs.example.org")),
            ":pserver:alice@cvs.example.org:/cvs",
        )

        val (_, notification) = BranchFixtures.notified<Unit>(project.get()) {
            BrowseCvsRepositoryAction.reportFailure(project.get(), failure, NotificationType.ERROR)
        }

        assertEquals(NotificationType.ERROR, notification.type)
        assertTrue(notification.content.startsWith("The CVS server name cvs.example.org is not known."), notification.content)
        assertEquals(listOf("Show Details"), notification.actions.map { it.templateText })

        val shown = mutableListOf<String>()
        val previous = CvsErrorNotifier.showDetails
        CvsErrorNotifier.showDetails = { _, details -> shown += details }
        try {
            BranchFixtures.click(notification, "Show Details")
        } finally {
            CvsErrorNotifier.showDetails = previous
        }
        assertTrue(shown.single().contains("java.net.UnknownHostException"), "$shown")
    }
}
