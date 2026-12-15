package by.devlab.cvs.errors

import com.intellij.cvsSupport2.connections.CvsRootException
import com.intellij.cvsSupport2.connections.CvsRootException.Reason
import com.intellij.cvsSupport2.connections.CvsRootParser
import com.intellij.cvsSupport2.errorHandling.CvsException
import com.intellij.openapi.vcs.VcsException
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.netbeans.lib.cvsclient.connection.AuthenticationException
import org.netbeans.lib.cvsclient.connection.UnknownUserException
import java.io.EOFException
import java.io.IOException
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
        for (server in listOf("cvs server: nothing known about x", "cvs [update aborted]: no repository")) {
            assertEquals("The CVS server reported: $server", CvsErrorPresenter.text(VcsException(server)))
        }
        assertEquals("cvsroot is not set: check it", CvsErrorPresenter.text(VcsException("cvsroot is not set: check it")))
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
        assertEquals("NullPointerException", CvsErrorPresenter.text(VcsException(NullPointerException())))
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
            // An @ in the repository path is not the separator of user and host.
            Form(":pserver:alice@cvs.example.org:/cvs/my@repo", "cvs.example.org", "alice"),
            Form(":pserver:alice:secret@cvs.example.org:/cvs/my@repo", "cvs.example.org", "alice"),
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

    @Test
    @DisplayName("Warning stays a warning")
    fun warningStaysAWarning() {
        val warning = VcsException("cvs update: warning: `X' was lost").setIsWarning(true)

        val rewritten = CvsErrorPresenter.userOriented(warning)

        assertSame(warning, rewritten)
        assertTrue(rewritten.isWarning)
        assertEquals("cvs update: warning: `X' was lost", rewritten.message)
    }

    @Test
    @DisplayName("Rewriting twice changes nothing")
    fun rewritingTwiceChangesNothing() {
        val once = CvsErrorPresenter.userOriented(timeout())

        assertSame(once, CvsErrorPresenter.userOriented(once))
        assertSame(once, CvsErrorPresenter.userOriented(listOf<VcsException>(once)).single())
    }

    @Test
    @DisplayName("Error without a root gets no root")
    fun errorWithoutARootGetsNoRoot() {
        val rewritten = CvsErrorPresenter.userOriented(VcsException("cvs update: no such tag"))

        assertFalse(rewritten is CvsException, "the error tab would offer Reconfigure CVS Root without a root")
        assertEquals("The CVS server reported: cvs update: no such tag Check the name of the tag or branch.", rewritten.message)
        assertEquals("cvs update: no such tag", CvsErrorPresenter.originalText(rewritten))

        // An error that carried a root keeps it, and its cause stays at the same depth.
        val original = timeout()
        val withRoot = CvsErrorPresenter.userOriented(original)
        assertEquals(root, (withRoot as CvsException).cvsRoot)
        assertSame(original.cause, withRoot.cause)
        assertFalse(withRoot.isWarning)
    }

    @Test
    @DisplayName("Error tab shows the technical text second")
    fun errorTabShowsTheTechnicalTextSecond() {
        val lines = CvsErrorPresenter.treeLines(CvsErrorPresenter.userOriented(timeout()))

        assertTrue(lines.first().startsWith("The CVS server cvs.example.org did not answer in time"), lines.first())
        assertTrue(lines.drop(1).any { "Timeout while trying to connect to host: cvs.example.org" in it }, lines.joinToString())

        // An error whose text is kept verbatim is not listed twice.
        val kept = CvsErrorPresenter.userOriented(VcsException("Entries file is corrupted"))
        assertEquals(listOf("Entries file is corrupted"), CvsErrorPresenter.treeLines(kept).toList())
    }

    @Test
    @DisplayName("Details hold the technical text")
    fun detailsHoldTheTechnicalText() {
        for (error in listOf<VcsException>(timeout(), CvsErrorPresenter.userOriented(timeout()))) {
            val details = CvsErrorPresenter.details(error)

            assertTrue("Timeout while trying to connect to host: cvs.example.org" in details, details)
            assertTrue("CVS root: $root" in details, details)
            assertTrue("java.net.SocketTimeoutException: Connect timed out" in details, details)
        }
    }

    @Test
    @DisplayName("Password of the root is never shown")
    fun passwordOfTheRootIsNeverShown() {
        val withPassword = ":pserver:alice:secret@cvs.example.org:2401/cvs"
        // The library may repeat the root in its own message.
        val error = CvsException(
            AuthenticationException("Timeout while connecting to $withPassword", SocketTimeoutException("Connect timed out")),
            withPassword,
        )

        val text = CvsErrorPresenter.text(error)
        val details = CvsErrorPresenter.details(CvsErrorPresenter.userOriented(error))

        assertTrue("cvs.example.org" in text, text)
        assertFalse("secret" in text, text)
        assertTrue("CVS root: :pserver:alice:***@cvs.example.org:2401/cvs" in details, details)
        assertFalse("secret" in details, details)

        // An @ in the repository path does not move the place of the password.
        val atInPath = CvsException(SocketTimeoutException("Read timed out"), ":pserver:alice:secret@cvs.example.org:/cvs/my@repo")
        assertTrue("CVS root: :pserver:alice:***@cvs.example.org:/cvs/my@repo" in CvsErrorPresenter.details(atInPath))
    }

    @Test
    @DisplayName("Summary counts the further errors")
    fun summaryCountsTheFurtherErrors() {
        val first = VcsException("cvs update: no such tag")

        assertEquals(CvsErrorPresenter.text(first), CvsErrorPresenter.summary(listOf(first)))
        assertEquals(
            CvsErrorPresenter.text(first) + " (1 more error(s).)",
            CvsErrorPresenter.summary(listOf(first, VcsException("cvs update: cannot find module `x'"))),
        )
    }

    @Test
    @DisplayName("Baseline file error tells the user what to do")
    fun baselineFileErrorTellsTheUserWhatToDo() {
        val text = CvsErrorPresenter.localText(AccessDeniedException("C:\\cache\\baseline.dat"))

        assertTrue(text.startsWith("Cannot read or write"), text)
        assertTrue("baseline.dat" in text, text)
        assertTrue("Close the program that holds the file" in text, text)
    }

    @Test
    @DisplayName("Baseline message of the plugin stays as it is")
    fun baselineMessageOfThePluginStaysAsItIs() {
        val sentence = "A local CVS content baseline operation is already running."

        assertEquals(sentence, CvsErrorPresenter.localText(IOException(sentence)))
    }

    @Test
    @DisplayName("Truncated local file is not a lost connection")
    fun truncatedLocalFileIsNotALostConnection() {
        val text = CvsErrorPresenter.localText(EOFException())

        assertFalse("connection" in text, text)
        assertEquals("EOFException", text)
        // Review focus: a socket failure of a local operation keeps its text too, and a blank message is the class name.
        assertEquals("Socket closed", CvsErrorPresenter.localText(SocketException("Socket closed")))
        assertEquals("IOException", CvsErrorPresenter.localText(IOException(" ")))
    }

    @Test
    @DisplayName("Test Connection failure after the login is not a refused login")
    fun testConnectionFailureAfterTheLoginIsNotARefusedLogin() {
        // Code review: the test command wraps its failures in an AuthenticationException although the login succeeded.
        val serverError = VcsException("cvs [checkout aborted]: Permission denied")
        val expected = "The CVS server reported: cvs [checkout aborted]: Permission denied Ask the CVS administrator for " +
            "access to the repository."

        assertEquals(expected, CvsErrorPresenter.testCommandFailure(AuthenticationException(serverError.message, serverError), root))
        assertEquals(expected, CvsErrorPresenter.testCommandFailure(AuthenticationException(serverError.message, null), root))
        val lost = CvsErrorPresenter.testCommandFailure(AuthenticationException("Connection reset", SocketException("Connection reset")), root)
        assertTrue(lost.startsWith("The connection to the CVS server cvs.example.org was lost"), lost)

        // The logged details hide the password of the tested root, which such a failure does not carry itself.
        val withPassword = ":pserver:alice:secret@cvs.example.org:/cvs"
        val details = CvsErrorPresenter.details(AuthenticationException("Cannot open $withPassword", null), withPassword)
        assertTrue("CVS root: :pserver:alice:***@cvs.example.org:/cvs" in details, details)
        assertFalse("secret" in details, details)
    }

    private val form = ":pserver:user@host:/path/to/repository"

    @Test
    @DisplayName("Empty root asks for the form")
    fun emptyRootAsksForTheForm() {
        val error = assertThrows<CvsRootException> { CvsRootParser.valueOf("", true) }

        assertEquals("The CVS root is empty. Enter it as $form.", CvsErrorPresenter.text(error))
    }

    @Test
    @DisplayName("Unknown method lists the supported ones")
    fun unknownMethodListsTheSupportedOnes() {
        val error = assertThrows<CvsRootException> { CvsRootParser.valueOf(":pservr:alice@cvs.example.org:/cvs", true) }

        assertEquals(
            "The CVS root :pservr:alice@cvs.example.org:/cvs is not valid: the connection method is missing or not " +
                "supported. Use :pserver:, :ext: or :ssh:, for example $form.",
            CvsErrorPresenter.text(error),
        )
    }

    @Test
    @DisplayName("Unreadable address asks for the form")
    fun unreadableAddressAsksForTheForm() {
        val error = CvsRootException("wrong remote repository: :pserver:alice", Reason.ADDRESS, ":pserver:alice")

        assertEquals(
            "The CVS root :pserver:alice is not valid: the user, host or repository path cannot be read. Enter it as $form.",
            CvsErrorPresenter.text(error),
        )
    }

    @Test
    @DisplayName("Password of an invalid root is hidden")
    fun passwordOfAnInvalidRootIsHidden() {
        val cvsRoot = ":pservr:alice:secret@cvs.example.org:/cvs"
        val error = CvsRootException("Invalid CVS root: \n$cvsRoot", Reason.METHOD, cvsRoot)

        val text = CvsErrorPresenter.text(error)
        val details = CvsErrorPresenter.details(error)

        assertTrue(":pservr:alice:***@cvs.example.org:/cvs" in text, text)
        assertFalse("secret" in text, text)
        assertTrue("CVS root: :pservr:alice:***@cvs.example.org:/cvs" in details, details)
        assertFalse("secret" in details, details)
    }

    @Test
    @DisplayName("Invalid root forms")
    fun invalidRootForms() {
        // Review focus: the password is hidden with a port too, and a root without a user or a password stays whole.
        val withPort = ":pservr:alice:secret@cvs.example.org:2401/cvs"
        val portError = CvsRootException("Invalid CVS root: \n$withPort", Reason.METHOD, withPort)
        assertTrue(":pservr:alice:***@cvs.example.org:2401/cvs" in CvsErrorPresenter.text(portError))
        assertFalse("secret" in CvsErrorPresenter.text(portError) + CvsErrorPresenter.details(portError))

        val noUser = ":pservr:cvs.example.org:/cvs"
        assertTrue(noUser in CvsErrorPresenter.text(CvsRootException("Invalid CVS root: \n$noUser", Reason.METHOD, noUser)))
    }

    @Test
    @DisplayName("Wrapped root failure is still an invalid root")
    fun wrappedRootFailureIsStillAnInvalidRoot() {
        // Review focus: the root failure is found inside another exception and wins over the connection rules.
        val rootFailure = CvsRootException("Empty CVS root", Reason.EMPTY, "")
        val wrapped = VcsException(rootFailure)
        val underTimeout = SocketTimeoutException("Read timed out").apply { initCause(rootFailure) }

        assertEquals(CvsErrorPresenter.Kind.BAD_ROOT, CvsErrorPresenter.classify(wrapped))
        assertEquals("The CVS root is empty. Enter it as $form.", CvsErrorPresenter.text(wrapped))
        assertEquals(CvsErrorPresenter.Kind.BAD_ROOT, CvsErrorPresenter.classify(underTimeout))
        assertFalse(CvsErrorPresenter.isConnection(underTimeout))
    }

    @Test
    @DisplayName("Root failure without a reason keeps the library text")
    fun rootFailureWithoutAReasonKeepsTheLibraryText() {
        assertEquals(
            "The CVS root is not valid: Something else. Enter it as $form.",
            CvsErrorPresenter.text(CvsRootException("Something else")),
        )
    }

    @Test
    @DisplayName("Password with a slash, an at sign or a colon is hidden")
    fun passwordWithASlashAnAtSignOrAColonIsHidden() {
        for (password in listOf("se/cret", "se@cret", "se:cret", "s/e@c:r/et", "/secret")) {
            val withPassword = ":pserver:alice:$password@cvs.example.org:2401/cvs"
            val error = CvsException(
                AuthenticationException("Timeout while connecting to $withPassword", SocketTimeoutException("Connect timed out")),
                withPassword,
            )

            val text = CvsErrorPresenter.text(error)
            val details = CvsErrorPresenter.details(CvsErrorPresenter.userOriented(error))

            assertFalse("cret" in text, "$password: $text")
            assertTrue("CVS root: :pserver:alice:***@cvs.example.org:2401/cvs" in details, "$password: $details")
            assertFalse("cret" in details, "$password: $details")
        }
    }

    @Test
    @DisplayName("Password is hidden in the other root forms")
    fun passwordIsHiddenInTheOtherRootForms() {
        val roots = listOf(
            ":ext:alice:se/cret@cvs.example.org:/cvs",
            ":ssh:alice:se/cret@cvs.example.org:/cvs",
            "alice:se/cret@cvs.example.org:/cvs",
            ":pserver;username=alice;password=se/cr:et;hostname=cvs.example.org:/cvs",
            ":pservr:alice:se/cret@cvs.example.org",
        )
        for (cvsRoot in roots) {
            val details = CvsErrorPresenter.details(CvsException(SocketTimeoutException("No answer from $cvsRoot"), cvsRoot))

            assertFalse("cret" in details, details)
            assertFalse("cr:et" in details, details)
            assertTrue("***" in details, details)
        }
    }

    @Test
    @DisplayName("Root without a password stays whole")
    fun rootWithoutAPasswordStaysWhole() {
        val roots = listOf(
            ":pserver:alice@cvs.example.org:/cvs",
            ":pserver:alice@cvs.example.org:2401/cvs/my@repo",
            ":pserver:cvs.example.org:/cvs",
            ":ext:alice@cvs.example.org:/cvs",
            ":local:C:/repo/my@repo/x",
            "C:/repo/my@repo/x",
        )
        for (cvsRoot in roots) {
            val details = CvsErrorPresenter.details(CvsException(SocketTimeoutException("Read timed out"), cvsRoot))

            assertTrue("CVS root: $cvsRoot\n" in details, details)
        }
    }

    @Test
    @DisplayName("Password quoted without the whole root is hidden")
    fun passwordQuotedWithoutTheWholeRootIsHidden() {
        val withPassword = ":pserver:alice:se/cret@cvs.example.org:/cvs"
        val error = CvsException(IllegalStateException("Cannot open alice:se/cret@cvs.example.org"), withPassword)
        val shown = CvsErrorPresenter.userOriented(error)

        val all = listOf(CvsErrorPresenter.text(error), CvsErrorPresenter.details(shown)) + CvsErrorPresenter.treeLines(shown)

        all.forEach { assertFalse("cret" in it, it) }
        assertEquals("Cannot open alice:***@cvs.example.org", CvsErrorPresenter.text(error))
    }

    @Test
    @DisplayName("Error tab lines hide the password")
    fun errorTabLinesHideThePassword() {
        val withPassword = ":pserver:alice:se/cret@cvs.example.org:/cvs"
        val error = loginFailure("Timeout while connecting to $withPassword", SocketTimeoutException("Connect timed out"), withPassword)

        val lines = CvsErrorPresenter.treeLines(CvsErrorPresenter.userOriented(error))

        assertEquals("Timeout while connecting to :pserver:alice:***@cvs.example.org:/cvs", lines[1])
    }

    @Test
    @DisplayName("Tag loading log line hides the password")
    fun tagLoadingLogLineHidesThePassword() {
        assertEquals(
            ":pserver:alice:***@cvs.example.org:/cvs",
            CvsErrorPresenter.rootWithoutPassword(":pserver:alice:se/cret@cvs.example.org:/cvs"),
        )
        assertEquals(root, CvsErrorPresenter.rootWithoutPassword(root))
    }
}
