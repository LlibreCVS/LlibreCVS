package by.devlab.cvs

import com.intellij.cvsSupport2.config.CvsApplicationLevelConfiguration
import com.intellij.cvsSupport2.config.CvsRootConfiguration
import com.intellij.cvsSupport2.config.ui.Cvs2SettingsEditPanel
import com.intellij.cvsSupport2.cvsExecution.CvsOperationExecutor
import com.intellij.cvsSupport2.cvsExecution.CvsOperationExecutorCallback
import com.intellij.cvsSupport2.cvshandlers.CommandCvsHandler
import com.intellij.cvsSupport2.cvsoperations.cvsContent.GetModulesListOperation
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.ui.TestDialog
import com.intellij.openapi.ui.TestDialogManager
import com.intellij.openapi.ui.TestInputDialog
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.junit5.TestApplication
import com.intellij.testFramework.junit5.fixture.projectFixture
import com.intellij.testFramework.junit5.fixture.tempPathFixture
import com.intellij.testFramework.runInEdtAndWait
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.RegisterExtension
import org.netbeans.lib.cvsclient.connection.PServerPasswordScrambler
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.nio.file.Files
import java.nio.file.Path
import javax.swing.JButton
import kotlin.io.path.readLines
import kotlin.io.path.writeText

/**
 * Capability cvs-connections, requirement "A refused pserver login asks for another password": the Test Connection
 * button of the CVS root settings against the throwaway pserver, and against a stub socket for the answers that server
 * does not give. The password prompt and the message dialogs are replaced; the password file is a temporary one.
 */
@TestApplication
class PServerLoginRefusedTest {

    private val tempDir = tempPathFixture()
    private val project = projectFixture(tempDir)
    private val configuration get() = CvsApplicationLevelConfiguration.getInstance()
    private lateinit var passwordFile: Path
    private var previousPasswordFile: String? = null
    private var previousTimeout = 0
    private var previousDialog: TestDialog? = null
    private var previousInput: TestInputDialog? = null

    private val prompts = mutableListOf<String>()
    private val dialogs = mutableListOf<String>()

    /** What the user does at each password prompt: the typed password, or null for Cancel; no more means Cancel. */
    private var answers = ArrayDeque<() -> String?>()

    @BeforeEach
    fun setUp() {
        previousPasswordFile = configuration.PATH_TO_PASSWORD_FILE
        previousTimeout = configuration.TIMEOUT
        passwordFile = Files.createTempFile(session.server.workDirectory, "cvspass-", "")
        configuration.PATH_TO_PASSWORD_FILE = passwordFile.toString()
        previousDialog = TestDialogManager.setTestDialog(TestDialog { dialogs += it; Messages.OK })
        previousInput = TestDialogManager.setTestInputDialog(
            TestInputDialog { message -> prompts += message; answers.removeFirstOrNull()?.invoke() },
        )
    }

    @AfterEach
    fun tearDown() {
        TestDialogManager.setTestInputDialog(previousInput ?: TestInputDialog.DEFAULT)
        TestDialogManager.setTestDialog(previousDialog ?: TestDialog.DEFAULT)
        configuration.TIMEOUT = previousTimeout
        configuration.PATH_TO_PASSWORD_FILE = previousPasswordFile
    }

    @Test
    @DisplayName("Mistyped password is asked again")
    fun mistypedPasswordIsAskedAgain() {
        // The crypt hash of "right".
        userOnServer("dora", "aaCdRsIJH/1dA")
        val root = session.server.cvsRoot("dora")

        testConnection(root, { "wrong" }, { "wrong again" }, { "right" })

        val again = "The CVS server 127.0.0.1 refused the login of user dora: Wrong password or unknown user.\nEnter password for $root"
        assertEquals(listOf("Enter password for $root", again, again), prompts)
        assertEquals(listOf("Connection successful"), dialogs)
        assertEquals(listOf(entry(root, "right")), passwordFile.readLines())

        // Later commands use the stored password without a prompt.
        prompts.clear()
        val executor = listModules(root, quiet = false)
        assertTrue(executor.hasNoErrors(), "${executor.result.errors}")
        assertEquals(emptyList<String>(), prompts)
    }

    @Test
    @DisplayName("Unknown user answer asks again")
    fun unknownUserAnswerAsksAgain() {
        val root = session.server.cvsRoot("erin")

        testConnection(root, { "wrong" }, { userOnServer("erin", ""); "right" })

        println("server answer in the prompt: ${prompts.getOrNull(1)}")
        assertEquals(2, prompts.size, "$prompts $dialogs")
        assertTrue(prompts[1].startsWith("The CVS server 127.0.0.1 refused the login of user erin: "), prompts[1])
        assertTrue(prompts[1].endsWith(".\nEnter password for $root"), prompts[1])
        assertEquals(listOf("Connection successful"), dialogs)
        assertEquals(listOf(entry(root, "right")), passwordFile.readLines())
    }

    @Test
    @DisplayName("Refused stored password is replaced or forgotten")
    fun refusedStoredPasswordIsReplacedOrForgotten() {
        for (answer in listOf(
            "I HATE YOU", "error 0 root: no such user", "error 0 no such user", "E Fatal error, aborting.", "E login denied",
        )) {
            stub("$answer\n").use { server ->
                // The root is a prefix of the other root, whose password must stay.
                val other = entry(root(server) + "root", "other")
                passwordFile.writeText("$other\n${entry(root(server), "old")}\n")
                prompts.clear()
                dialogs.clear()

                testConnection(root(server))

                assertEquals(1, prompts.size, "$answer: $prompts $dialogs")
                assertTrue(prompts[0].startsWith("The CVS server 127.0.0.1 refused the login of user alice: "), prompts[0])
                assertEquals(2, prompts[0].lines().size, prompts[0])
                val cancelled = "The login to 127.0.0.1 was cancelled. If the CVS root is now offline, turn offline mode " +
                    "off with VCS > CVS > Toggle Offline Mode."
                assertEquals(listOf(cancelled), dialogs, answer)
                assertEquals(listOf(other), passwordFile.readLines(), answer)

                // The next test asks at once instead of sending the refused password, or the other root's one.
                testConnection(root(server))
                assertEquals("Enter password for ${root(server)}", prompts[1], answer)
                assertEquals(2, prompts.size, answer)
            }
        }
    }

    @Test
    @DisplayName("Failure that is not about the login does not ask")
    fun failureThatIsNotAboutTheLoginDoesNotAsk() {
        fun check(root: String, expected: String) {
            val stored = entry(root, "stored")
            passwordFile.writeText("$stored\n")
            dialogs.clear()
            testConnection(root, { "typed" })
            assertEquals(emptyList<String>(), prompts, expected)
            assertEquals(1, dialogs.size, "$dialogs")
            assertTrue(dialogs[0].contains(expected), "expected $expected in ${dialogs[0]}")
            assertEquals(listOf(stored), passwordFile.readLines(), expected)
        }
        check(session.server.cvsRoot("alice") + "-missing", "no such repository")
        for ((answer, expected) in listOf(
            "" to "No response from server",
            "error 0 /cvs: no such repository\nI HATE YOU\n" to "no such repository",
            "E Protocol error: Root says \"/a\" but pserver says \"/b\"\n" to "Protocol error",
            "E cvs [pserver aborted]: out of memory\n" to "out of memory",
            "SSH-2.0-OpenSSH_9.9\n" to "SSH-2.0",
        )) {
            stub(answer).use { check(root(it), expected) }
        }
        val closed = stub("").apply { close() }
        check(root(closed), "Cannot connect to the CVS server 127.0.0.1")
        configuration.TIMEOUT = 1
        stub(null).use { check(root(it), "did not answer in time") }
    }

    @Test
    @DisplayName("Command asks again, a quiet one does not")
    fun commandAsksAgainAQuietOneDoesNot() {
        stub("error 0 alice: no such user\n").use { server ->
            val stored = entry(root(server), "stored")
            passwordFile.writeText("$stored\n")

            val quiet = listModules(root(server), quiet = true)
            assertEquals(emptyList<String>(), prompts)
            assertTrue(quiet.result.errors.single().message.contains("refused the login of user alice"))
            assertEquals(listOf(stored), passwordFile.readLines())

            listModules(root(server), quiet = false)
            assertEquals(1, prompts.size, "$prompts")
            assertEquals(emptyList<String>(), passwordFile.readLines())
        }
    }

    /** Presses Test Connection of the CVS root settings with [root] entered; the user answers the prompts with [answers]. */
    private fun testConnection(root: String, vararg answers: () -> String?) {
        this.answers = ArrayDeque(answers.toList())
        runInEdtAndWait {
            val panel = Cvs2SettingsEditPanel(project.get(), false)
            panel.updateFrom(configurationOf(root))
            val button = Cvs2SettingsEditPanel::class.java.getDeclaredField("myTestButton").apply { isAccessible = true }
                .get(panel) as JButton
            button.doClick()
            PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()
        }
    }

    /** Runs the list of modules of [root] as a command of the plugin. */
    private fun listModules(root: String, quiet: Boolean): CvsOperationExecutor {
        val executor = CvsOperationExecutor(false, project.get(), ModalityState.nonModal())
        executor.setShowErrors(false)
        executor.setIsQuietOperation(quiet)
        val operation = GetModulesListOperation(configurationOf(root).createSettings())
        executor.performActionSync(CommandCvsHandler("List modules", operation), CvsOperationExecutorCallback.EMPTY)
        return executor
    }

    private fun configurationOf(root: String): CvsRootConfiguration =
        CvsApplicationLevelConfiguration.createNewConfiguration(configuration).apply { CVS_ROOT = root }

    private fun entry(root: String, password: String) = "$root ${PServerPasswordScrambler.getInstance().scramble(password)}"

    /** Adds [user] to the throwaway server; an empty [hash] lets any password in. */
    private fun userOnServer(user: String, hash: String) {
        val passwd = session.server.repositoryFile("CVSROOT/passwd")
        passwd.writeText((passwd.readLines() + "$user:$hash:${System.getProperty("user.name")}").joinToString("") { "$it\n" })
    }

    private fun root(server: ServerSocket) = ":pserver:alice@127.0.0.1:${server.localPort}/cvs"

    /** A server that answers every login request with [answer] and closes the connection; null: it never answers. */
    private fun stub(answer: String?): ServerSocket {
        val server = ServerSocket(0, 50, InetAddress.getLoopbackAddress())
        Thread({
            try {
                while (true) {
                    val socket = server.accept()
                    val input = socket.getInputStream().bufferedReader(Charsets.US_ASCII)
                    while (input.readLine()?.startsWith("END AUTH REQUEST") == false) Unit
                    if (answer == null) continue
                    socket.getOutputStream().write(answer.toByteArray(Charsets.US_ASCII))
                    socket.close()
                }
            } catch (_: IOException) {
                // The test closed the server.
            }
        }, "pserver-stub").apply { isDaemon = true }.start()
        return server
    }

    companion object {
        @JvmField
        @RegisterExtension
        val session = CvsTestSession()
    }
}
