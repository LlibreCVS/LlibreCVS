package by.devlab.cvs.errors

import by.devlab.cvs.errors.CvsErrorPresenter.Kind
import com.intellij.cvsSupport2.errorHandling.CvsException
import com.intellij.openapi.vcs.VcsException
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.netbeans.lib.cvsclient.connection.AuthenticationException
import org.netbeans.lib.cvsclient.connection.UnknownUserException
import java.io.EOFException
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.nio.file.AccessDeniedException

/**
 * Capability error-reporting: how a CVS failure is classified and worded. The failures are built by hand the way the
 * CVS library builds them (design.md "Context"); nothing connects to a server.
 */
class CvsErrorPresenterTest {

    private val root = ":pserver:alice@cvs.example.org:/cvs"

    /** A failure of the connect and login phase: the library wraps the net exception in an AuthenticationException. */
    private fun loginFailure(text: String, cause: Throwable, cvsRoot: String = root) =
        CvsException(AuthenticationException(text, cause), cvsRoot)

    private fun timeout(cvsRoot: String = root) = loginFailure(
        "Timeout while trying to connect to host: cvs.example.org", SocketTimeoutException("Connect timed out"), cvsRoot,
    )

    @Test
    @DisplayName("Timeout names the host and the 10 s wait")
    fun timeoutNamesTheHostAndThe10SWait() {
        assertEquals(
            "The CVS server cvs.example.org did not answer in time (the plugin waits at most 10 s for the connection). " +
                "Check the network or VPN and repeat the operation.",
            CvsErrorPresenter.text(timeout()),
        )
        assertTrue(CvsErrorPresenter.isConnection(timeout()))
    }

    @Test
    @DisplayName("Refused connection names the host")
    fun refusedConnectionNamesTheHost() {
        val expected = "Cannot connect to the CVS server cvs.example.org. Check the network or VPN, and the host and port " +
            "of the CVS root."
        assertEquals(
            expected,
            CvsErrorPresenter.text(loginFailure("Cannot connect to host", ConnectException("Connection refused: connect"))),
        )
        assertEquals(
            expected,
            CvsErrorPresenter.text(loginFailure("Cannot connect to host", NoRouteToHostException("No route to host"))),
        )
    }

    @Test
    @DisplayName("Connection reset during login is not a refused login")
    fun connectionResetDuringLoginIsNotARefusedLogin() {
        val text = CvsErrorPresenter.text(loginFailure("I/O error while connecting", SocketException("Connection reset")))

        assertTrue(text.startsWith("Cannot connect to the CVS server cvs.example.org."), text)
        assertFalse(text.contains("password"), text)
    }

    @Test
    @DisplayName("Unknown host is named")
    fun unknownHostIsNamed() {
        val text = CvsErrorPresenter.text(
            loginFailure("Unknown host: cvs.example.org", UnknownHostException("cvs.example.org")),
        )

        assertEquals(
            "The CVS server name cvs.example.org is not known. Check the network or VPN and the host name of the CVS root.",
            text,
        )
    }

    @Test
    @DisplayName("Lost connection says what stays")
    fun lostConnectionSaysWhatStays() {
        for (cause in listOf(SocketException("Connection reset"), EOFException())) {
            val error = CvsException(cause, root)
            val text = CvsErrorPresenter.text(error)

            assertEquals(
                "The connection to the CVS server cvs.example.org was lost during the operation. Files already " +
                    "processed stay as they are. Repeat the operation.",
                text,
            )
            assertTrue(CvsErrorPresenter.isConnection(error))
        }
    }

    @Test
    @DisplayName("Failure without a root omits the host")
    fun failureWithoutARootOmitsTheHost() {
        val text = CvsErrorPresenter.text(VcsException(SocketTimeoutException("Read timed out")))

        assertTrue(text.startsWith("The CVS server did not answer in time (the plugin waits at most 10 s"), text)
    }

    @Test
    @DisplayName("Refused login names the user")
    fun refusedLoginNamesTheUser() {
        val error = CvsException(UnknownUserException("Wrong password or unknown user."), root)

        assertEquals(
            "The CVS server cvs.example.org refused the login of user alice: Wrong password or unknown user. Repeat " +
                "the operation and enter the password again.",
            CvsErrorPresenter.text(error),
        )
        assertFalse(CvsErrorPresenter.isConnection(error))
    }

    @Test
    @DisplayName("Cancelled login points to offline mode")
    fun cancelledLoginPointsToOfflineMode() {
        assertEquals(
            "The login to cvs.example.org was cancelled. If the CVS root is now offline, turn offline mode off with " +
                "VCS > CVS > Toggle Offline Mode.",
            CvsErrorPresenter.text(CvsException("Authentication canceled", root)),
        )
    }

    @Test
    @DisplayName("Server message is quoted verbatim")
    fun serverMessageIsQuotedVerbatim() {
        assertEquals(
            "The CVS server reported: cvs update: cannot find module `x'",
            CvsErrorPresenter.text(VcsException("cvs update: cannot find module `x'")),
        )
        // The three forms a server message starts with; anything else is not a server message.
        assertEquals(Kind.SERVER, CvsErrorPresenter.classify(VcsException("cvs server: nothing known about x")))
        assertEquals(Kind.SERVER, CvsErrorPresenter.classify(VcsException("cvs [update aborted]: no repository")))
        assertEquals(Kind.OTHER, CvsErrorPresenter.classify(VcsException("cvsroot is not set: check it")))
    }

    @Test
    @DisplayName("Known server message gets advice")
    fun knownServerMessageGetsAdvice() {
        val advice = mapOf(
            "cvs commit: Up-to-date check failed for `Foo.java'" to "Update the file and commit again.",
            "cvs [update aborted]: no such tag v9" to "Check the name of the tag or branch.",
            "cvs [commit aborted]: /cvs/x: Permission denied" to "Ask the CVS administrator for access to the repository.",
            "cvs commit: sticky tag `v1' for file `Foo.java' is not a branch" to
                "Switch the file to a branch or the trunk before committing.",
        )
        for ((server, sentence) in advice) {
            assertEquals("The CVS server reported: $server $sentence", CvsErrorPresenter.text(VcsException(server)))
        }
    }

    @Test
    @DisplayName("Local file error tells the user what to do")
    fun localFileErrorTellsTheUserWhatToDo() {
        val text = CvsErrorPresenter.text(VcsException(AccessDeniedException("C:\\work\\Foo.java")))

        assertEquals(
            "Cannot read or write C:\\work\\Foo.java. Close the program that holds the file, check that it is not " +
                "read-only, and repeat the operation.",
            text,
        )
    }

    @Test
    @DisplayName("Other failure keeps its text")
    fun otherFailureKeepsItsText() {
        assertEquals("Entries file is corrupted", CvsErrorPresenter.text(VcsException("Entries file is corrupted")))
        // A blank text becomes the class name of the failure, never a reference to the log.
        assertEquals("IllegalStateException", CvsErrorPresenter.text(IllegalStateException("  ")))
    }

    @Test
    @DisplayName("CVS root forms")
    fun cvsRootForms() {
        data class Form(val root: String?, val host: String?, val user: String?)

        val forms = listOf(
            Form(":pserver:alice@cvs.example.org:/cvs", "cvs.example.org", "alice"),
            Form(":ext:alice@host:/cvs", "host", "alice"),
            Form(":pserver:alice:secret@host:2401/cvs", "host", "alice"),
            Form(":pserver:host:/cvs", "host", null),
            Form(":pserver:alice@host:C:/repo", "host", "alice"),
            Form(":local:C:/repo", null, null),
            Form(null, null, null),
        )
        for (form in forms) {
            val timedOut = CvsErrorPresenter.text(VcsException(SocketTimeoutException("Read timed out")), form.root)
            val refused = CvsErrorPresenter.text(VcsException(UnknownUserException("Wrong password.")), form.root)
            val server = if (form.host == null) "The CVS server" else "The CVS server ${form.host}"
            val login = if (form.user == null) "the login" else "the login of user ${form.user}"

            assertTrue(timedOut.startsWith("$server did not answer in time"), "${form.root}: $timedOut")
            assertTrue(refused.startsWith("$server refused $login: Wrong password. Repeat"), "${form.root}: $refused")
            assertFalse(timedOut.contains("secret") || refused.contains("secret"), "${form.root}: $timedOut $refused")
        }
    }
}
