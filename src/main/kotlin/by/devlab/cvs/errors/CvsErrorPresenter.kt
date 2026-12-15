package by.devlab.cvs.errors

import com.intellij.cvsSupport2.errorHandling.CvsException
import org.netbeans.lib.cvsclient.connection.AuthenticationException
import org.netbeans.lib.cvsclient.connection.ConnectionSettings
import org.netbeans.lib.cvsclient.connection.UnknownUserException
import java.io.EOFException
import java.io.FileNotFoundException
import java.io.IOException
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.nio.file.FileSystemException

/**
 * The one place that words a CVS failure for the user: what happened and what to do. A failure is classified by the
 * exception types of its cause chain (the CVS library keeps the `java.net` cause), never by the library's message
 * text, which changes with the connection method.
 */
object CvsErrorPresenter {

    enum class Kind {
        TIMEOUT, UNREACHABLE, UNKNOWN_HOST, CONNECTION_LOST, LOGIN_REFUSED, LOGIN_CANCELLED, SERVER, LOCAL_FILE, OTHER
    }

    /** What a LibreCVS operation reports when no CVS command started and there is no error: the root is offline. */
    const val OFFLINE: String = "The CVS command did not run: the CVS root is in offline mode. Turn it off with " +
        "VCS > CVS > Toggle Offline Mode and repeat the operation."

    private const val MAX_DEPTH = 10
    private const val LOGIN_CANCELLED_MESSAGE = "Authentication canceled"
    private val SERVER_MESSAGE = Regex("""^cvs( \[[a-z]+ aborted]| [a-z]+)?: """)

    /** Advice for the server messages users meet most; the server text itself is always shown verbatim. */
    private val SERVER_ADVICE = listOf(
        "Up-to-date check failed" to "Update the file and commit again.",
        "no such tag" to "Check the name of the tag or branch.",
        "Permission denied" to "Ask the CVS administrator for access to the repository.",
        "is not a branch" to "Switch the file to a branch or the trunk before committing.",
    )

    fun classify(error: Throwable): Kind = classified(chain(error), error).first

    fun isConnection(error: Throwable): Boolean =
        classify(error) in setOf(Kind.TIMEOUT, Kind.UNREACHABLE, Kind.UNKNOWN_HOST, Kind.CONNECTION_LOST)

    fun text(error: Throwable, cvsRoot: String? = (error as? CvsException)?.cvsRoot): String {
        val (kind, matched) = classified(chain(error), error)
        val target = Target.of(cvsRoot)
        val server = if (target.host == null) "The CVS server" else "The CVS server ${target.host}"
        val toServer = if (target.host == null) "the CVS server" else "the CVS server ${target.host}"
        return when (kind) {
            Kind.TIMEOUT -> "$server did not answer in time (the plugin waits at most " +
                "${ConnectionSettings.MAX_CONNECT_TIMEOUT_MILLIS / 1000} s for the connection). Check the network or " +
                "VPN and repeat the operation."
            Kind.UNREACHABLE -> "Cannot connect to $toServer. Check the network or VPN, and the host and port of the " +
                "CVS root."
            Kind.UNKNOWN_HOST -> (if (target.host == null) "The CVS server name" else "The CVS server name ${target.host}") +
                " is not known. Check the network or VPN and the host name of the CVS root."
            Kind.CONNECTION_LOST -> "The connection to $toServer was lost during the operation. Files already " +
                "processed stay as they are. Repeat the operation."
            Kind.LOGIN_REFUSED -> server + " refused the login" + (target.user?.let { " of user $it" } ?: "") +
                ": ${libraryText(matched)}. Repeat the operation and enter the password again."
            Kind.LOGIN_CANCELLED -> (if (target.host == null) "The login" else "The login to ${target.host}") +
                " was cancelled. If the CVS root is now offline, turn offline mode off with VCS > CVS > Toggle " +
                "Offline Mode."
            Kind.LOCAL_FILE -> "Cannot read or write ${libraryText(matched)}. Close the program that holds the file, " +
                "check that it is not read-only, and repeat the operation."
            Kind.SERVER -> {
                val message = ownText(error)
                val advice = SERVER_ADVICE.firstOrNull { message.contains(it.first) }?.second
                "The CVS server reported: $message" + (advice?.let { " $it" } ?: "")
            }
            Kind.OTHER -> ownText(error)
        }
    }

    /** The error and its causes, outermost first. */
    private fun chain(error: Throwable): List<Throwable> =
        generateSequence(error) { it.cause.takeIf { cause -> cause !== it } }.take(MAX_DEPTH).toList()

    /** The kind and the outermost throwable of the chain that decided it (the error itself for the text rules). */
    private fun classified(chain: List<Throwable>, error: Throwable): Pair<Kind, Throwable> {
        fun first(vararg types: Class<out Throwable>) = chain.firstOrNull { t -> types.any { it.isInstance(t) } }

        first(SocketTimeoutException::class.java)?.let { return Kind.TIMEOUT to it }
        first(UnknownHostException::class.java)?.let { return Kind.UNKNOWN_HOST to it }
        first(ConnectException::class.java, NoRouteToHostException::class.java)?.let { return Kind.UNREACHABLE to it }
        first(UnknownUserException::class.java)?.let { return Kind.LOGIN_REFUSED to it }
        first(AuthenticationException::class.java)?.let {
            // The library wraps every input/output error of the connect and login phase in an AuthenticationException.
            return (if (first(IOException::class.java) != null) Kind.UNREACHABLE else Kind.LOGIN_REFUSED) to it
        }
        first(FileSystemException::class.java, FileNotFoundException::class.java)?.let { return Kind.LOCAL_FILE to it }
        first(SocketException::class.java, EOFException::class.java)?.let { return Kind.CONNECTION_LOST to it }
        val message = error.message.orEmpty()
        return when {
            message == LOGIN_CANCELLED_MESSAGE -> Kind.LOGIN_CANCELLED
            SERVER_MESSAGE.containsMatchIn(message) -> Kind.SERVER
            else -> Kind.OTHER
        } to error
    }

    /** The text of a failure that has no wording of its own; a blank one is the class name, never "see the log". */
    private fun ownText(error: Throwable): String = error.message?.takeIf { it.isNotBlank() } ?: error.javaClass.simpleName

    /** The library's text as a part of a sentence: the template adds the full stop. */
    private fun libraryText(matched: Throwable): String = ownText(matched).trim().removeSuffix(".")

    /** Host and user of a CVS root `:method:[user[:password]@]host[:port]/path`; a local root has neither. */
    private data class Target(val host: String?, val user: String?) {
        companion object {
            private val NONE = Target(null, null)

            fun of(cvsRoot: String?): Target {
                if (cvsRoot == null) return NONE
                var rest = cvsRoot.trim()
                if (rest.startsWith(":")) {
                    val methodEnd = rest.indexOf(':', 1)
                    if (methodEnd < 0) return NONE
                    val method = rest.substring(1, methodEnd).substringBefore(';')
                    if (method == "local" || method == "fork") return NONE
                    rest = rest.substring(methodEnd + 1)
                }
                val at = rest.lastIndexOf('@')
                val user = if (at < 0) null else rest.substring(0, at).substringBefore(':').takeIf { it.isNotEmpty() }
                val host = rest.substring(at + 1).takeWhile { it != ':' && it != '/' }
                // One letter before the colon is a Windows drive of a local path, not a host.
                return if (host.length < 2) NONE else Target(host, user)
            }
        }
    }
}
