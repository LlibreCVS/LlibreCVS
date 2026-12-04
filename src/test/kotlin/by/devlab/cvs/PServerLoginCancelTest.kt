package by.devlab.cvs

import com.intellij.cvsSupport2.config.CvsApplicationLevelConfiguration
import com.intellij.cvsSupport2.config.CvsRootConfiguration
import com.intellij.cvsSupport2.javacvsImpl.io.ReadWriteStatistics
import com.intellij.openapi.progress.ProcessCanceledException
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.progress.util.ProgressIndicatorBase
import com.intellij.testFramework.junit5.TestApplication
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.netbeans.lib.cvsclient.connection.AuthenticationException
import org.netbeans.lib.cvsclient.connection.IConnection
import com.intellij.cvsSupport2.javacvsImpl.io.StreamLogger
import java.io.BufferedReader
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

/**
 * Capability cvs-connections, requirement "A cancelled pserver login ends at once": logins against a fake pserver
 * socket on the loopback interface (no CVS server, no password file: the password is set on the settings).
 */
@TestApplication
class PServerLoginCancelTest {

    private val configuration get() = CvsApplicationLevelConfiguration.getInstance()
    private var previousTimeout = 0

    @BeforeEach
    fun rememberTimeout() {
        previousTimeout = configuration.TIMEOUT
    }

    @AfterEach
    fun restoreTimeout() {
        configuration.TIMEOUT = previousTimeout
    }

    @Test
    @DisplayName("Cancelled progress ends the login")
    fun cancelledProgressEndsTheLogin() {
        server().use { server ->
            val indicator = ProgressIndicatorBase()
            val login = CompletableFuture.supplyAsync {
                runCatching {
                    ProgressManager.getInstance().runProcess({ connection(server.localPort).open(StreamLogger()) }, indicator)
                }.exceptionOrNull()
            }
            server.accept().use { socket ->
                readLoginRequest(socket)
                val cancelled = System.nanoTime()
                indicator.cancel()
                val failure = login.get(5, TimeUnit.SECONDS)
                println("login ended ${elapsedMs(cancelled)} ms after the cancel: $failure")
                assertTrue(failure is ProcessCanceledException, "$failure")
            }
        }
    }

    @Test
    @DisplayName("Cancelled coroutine ends the login")
    fun cancelledCoroutineEndsTheLogin() {
        server().use { server ->
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            val failure = CompletableFuture<Throwable?>()
            val job = scope.launch {
                try {
                    connection(server.localPort).open(StreamLogger())
                    failure.complete(null)
                } catch (e: Throwable) {
                    failure.complete(e)
                    throw e
                }
            }
            server.accept().use { socket ->
                readLoginRequest(socket)
                val cancelled = System.nanoTime()
                scope.cancel()
                val error = failure.get(5, TimeUnit.SECONDS)
                println("login ended ${elapsedMs(cancelled)} ms after the cancel: $error")
                assertTrue(error is ProcessCanceledException || error is java.util.concurrent.CancellationException, "$error")
                assertTrue(job.isCancelled)
            }
        }
    }

    @Test
    @DisplayName("Unanswered login still times out")
    fun unansweredLoginStillTimesOut() {
        configuration.TIMEOUT = 2
        server().use { server ->
            val started = System.nanoTime()
            val login = CompletableFuture.supplyAsync {
                runCatching { connection(server.localPort).open(StreamLogger()) }.exceptionOrNull()
            }
            server.accept().use { socket ->
                readLoginRequest(socket)
                val failure = login.get(20, TimeUnit.SECONDS)
                val elapsed = elapsedMs(started)
                println("unanswered login failed after $elapsed ms: $failure")
                assertTrue(failure is AuthenticationException, "$failure")
                assertTrue(failure!!.message!!.contains("Timeout", ignoreCase = true), failure.message)
                assertTrue(elapsed in 1_900..10_000, "$elapsed ms")
            }
        }
    }

    @Test
    @DisplayName("Slow login answer is accepted")
    fun slowLoginAnswerIsAccepted() {
        server().use { server ->
            val login = CompletableFuture.supplyAsync {
                val connection = connection(server.localPort)
                connection.open(StreamLogger())
                try {
                    connection.getInputStream().bufferedReader(Charsets.US_ASCII).readLine()
                } finally {
                    connection.close()
                }
            }
            server.accept().use { socket ->
                readLoginRequest(socket)
                val output = socket.getOutputStream()
                output.write("I LO".toByteArray(Charsets.US_ASCII)); output.flush()
                Thread.sleep(1_000)
                output.write("VE YOU\n".toByteArray(Charsets.US_ASCII)); output.flush()
                Thread.sleep(1_000)
                output.write("ok\n".toByteArray(Charsets.US_ASCII)); output.flush()
                assertEquals("ok", login.get(20, TimeUnit.SECONDS))
            }
        }
    }

    private fun server() = ServerSocket(0, 50, InetAddress.getLoopbackAddress()).apply { soTimeout = 30_000 }

    /** A pserver connection to the fake server, made the way the plugin's operations make it. */
    private fun connection(port: Int): IConnection =
        CvsRootConfiguration().apply { CVS_ROOT = ":pserver:alice@127.0.0.1:$port/cvsroot" }
            .createSettings().apply { PASSWORD = "Ay=0=" }
            .createConnection(ReadWriteStatistics())

    private fun readLoginRequest(socket: Socket) {
        val input: BufferedReader = socket.getInputStream().bufferedReader(Charsets.US_ASCII)
        while (input.readLine()?.startsWith("END AUTH REQUEST") == false) Unit
    }

    private fun elapsedMs(since: Long) = (System.nanoTime() - since) / 1_000_000
}
