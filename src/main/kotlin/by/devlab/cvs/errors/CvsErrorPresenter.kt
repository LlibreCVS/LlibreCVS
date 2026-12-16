package by.devlab.cvs.errors

import com.intellij.cvsSupport2.connections.CvsRootException
import com.intellij.cvsSupport2.connections.CvsRootException.Reason
import com.intellij.cvsSupport2.errorHandling.CvsException
import com.intellij.openapi.vcs.VcsException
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
        BAD_ROOT, TIMEOUT, UNREACHABLE, UNKNOWN_HOST, CONNECTION_LOST, LOGIN_REFUSED, LOGIN_CANCELLED, SERVER, LOCAL_FILE, OTHER
    }

    /** What a LibreCVS operation reports when no CVS command started and there is no error: the root is offline. */
    const val OFFLINE: String = "The CVS command did not run: the CVS root is in offline mode. Turn it off with " +
        "VCS > CVS > Toggle Offline Mode and repeat the operation."

    /** What follows the failure text of Verify Local Content with Repository. */
    const val UNCHANGED_BASELINE: String = " The existing baseline was not changed."

    private const val ROOT_FORM = ":pserver:user@host:/path/to/repository"
    private const val MAX_DEPTH = 10
    private val LINE_BREAK = Regex("""\s*\R\s*""")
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

    @JvmOverloads
    fun text(error: Throwable, cvsRoot: String? = (error as? CvsException)?.cvsRoot): String {
        val (kind, matched) = classified(chain(error), error)
        if (matched is CvsRootException) return hide(matched.cvsRoot ?: cvsRoot, badRootText(matched))
        val target = Target.of(cvsRoot)
        val server = if (target.host == null) "The CVS server" else "The CVS server ${target.host}"
        val toServer = if (target.host == null) "the CVS server" else "the CVS server ${target.host}"
        return hide(cvsRoot, when (kind) {
            Kind.BAD_ROOT -> throw IllegalStateException("a root failure is worded above")
            Kind.TIMEOUT -> "$server did not answer in time (the plugin waits at most " +
                "${ConnectionSettings.MAX_CONNECT_TIMEOUT_MILLIS / 1000} s for the connection). Check the network or " +
                "VPN and repeat the operation."
            Kind.UNREACHABLE -> "Cannot connect to $toServer. Check the network or VPN, and the host and port of the " +
                "CVS root."
            Kind.UNKNOWN_HOST -> (if (target.host == null) "The CVS server name" else "The CVS server name ${target.host}") +
                " is not known. Check the network or VPN and the host name of the CVS root."
            Kind.CONNECTION_LOST -> "The connection to $toServer was lost during the operation. Files already " +
                "processed stay as they are. Repeat the operation."
            Kind.LOGIN_REFUSED -> refusalText(server, target, matched) +
                " Repeat the operation and enter the password again."
            Kind.LOGIN_CANCELLED -> (if (target.host == null) "The login" else "The login to ${target.host}") +
                " was cancelled. If the CVS root is now offline, turn offline mode off with VCS > CVS > Toggle " +
                "Offline Mode."
            Kind.LOCAL_FILE -> localFileText(matched)
            Kind.SERVER -> {
                val message = ownText(error)
                val advice = SERVER_ADVICE.firstOrNull { message.contains(it.first) }?.second
                "The CVS server reported: $message" + (advice?.let { " $it" } ?: "")
            }
            Kind.OTHER -> ownText(error)
        })
    }

    private fun refusalText(server: String, target: Target, refusal: Throwable): String =
        server + " refused the login" + (target.user?.let { " of user $it" } ?: "") + ": ${libraryText(refusal)}."

    /** One line for the password prompt that opens again: the server refused the login of [cvsRoot], and why. */
    fun loginRefused(refusal: AuthenticationException, cvsRoot: String): String {
        val target = Target.of(cvsRoot)
        val server = if (target.host == null) "The CVS server" else "The CVS server ${target.host}"
        return hide(cvsRoot, refusalText(server, target, refusal).replace(LINE_BREAK, " "))
    }

    /**
     * The text of a failed operation on local files (baseline, `CVS/Entries`): a file system error says what to do,
     * any other failure keeps its text. Unlike [text] it never words an end of file or a socket error as a lost
     * connection.
     */
    fun localText(error: Throwable): String {
        val fileError = chain(error).firstOrNull { it is FileSystemException || it is FileNotFoundException }
        return if (fileError != null) localFileText(fileError) else ownText(error)
    }

    private fun localFileText(matched: Throwable): String = "Cannot read or write ${libraryText(matched)}. Close the " +
        "program that holds the file, check that it is not read-only, and repeat the operation."

    /** What a wizard shows after a login that did not succeed: nothing for no error or a cancelled password prompt. */
    fun loginFailure(error: VcsException?): String? =
        if (error == null || classify(error) == Kind.LOGIN_CANCELLED) null else text(error)

    /** What Test Connection of the CVS root settings shows for a failure, classified with the root being tested. */
    fun testConnectionFailure(error: Throwable, cvsRoot: String): String = text(error, cvsRoot)

    /**
     * What Test Connection shows when its test command failed after the login succeeded. The command wraps every
     * failure in an `AuthenticationException`, which would word a server message as a refused login: the wrapped
     * failure is presented instead.
     */
    fun testCommandFailure(error: Throwable, cvsRoot: String): String {
        if (error !is AuthenticationException) return text(error, cvsRoot)
        return text(error.cause ?: VcsException(error.message.orEmpty()), cvsRoot)
    }

    /** What Test Connection shows when the password prompt for [cvsRoot] was cancelled. */
    fun loginCancelled(cvsRoot: String): String = text(CvsException(LOGIN_CANCELLED_MESSAGE, cvsRoot))

    /** The error in its user-oriented form; a warning and an already rewritten error are returned as they are. */
    fun userOriented(error: VcsException): VcsException {
        if (error.isWarning || error is UserOriented) return error
        val rewritten = if (error is CvsException) UserOrientedCvsException(text(error), error)
        else UserOrientedVcsException(text(error), error)
        error.virtualFile?.let { rewritten.virtualFile = it }
        return rewritten
    }

    fun userOriented(errors: List<VcsException>): List<VcsException> = errors.map { userOriented(it) }

    /** The text the CVS library or server gave, for code that matches on it. */
    fun originalText(error: VcsException): String = ((error as? UserOriented)?.original ?: error).message

    /** The lines of the error tab: the user-oriented text first, the technical text after it when it differs. */
    fun treeLines(error: VcsException): Array<String> {
        val original = (error as? UserOriented)?.original ?: return error.messages
        val cvsRoot = rootOf(original)
        val technical = original.messages.map { hide(cvsRoot, it) }
        return (listOf(error.message) + technical.filter { it != error.message }).toTypedArray()
    }

    /**
     * The technical text behind an error: its original messages, the CVS root without a password, the cause chain.
     * [knownRoot] is the root of a failure that does not carry one.
     */
    @JvmOverloads
    fun details(error: Throwable, knownRoot: String? = null): String {
        val source = (error as? UserOriented)?.original ?: error
        val badRoot = badRootOf(source)
        val cvsRoot = (source as? CvsException)?.cvsRoot ?: badRoot ?: knownRoot
        val lines = buildList {
            if (source is VcsException) addAll(source.messages) else add(ownText(source))
            if (cvsRoot != null) add("CVS root: $cvsRoot")
            chain(source).forEach { add(it.javaClass.name + (it.message?.let { message -> ": $message" } ?: "")) }
        }
        return hide(badRoot, hide(cvsRoot, lines.joinToString("\n")))
    }

    /** The root a root failure in the cause chain of [error] carries. */
    private fun badRootOf(error: Throwable): String? =
        chain(error).firstNotNullOfOrNull { (it as? CvsRootException)?.cvsRoot }?.takeIf { it.isNotEmpty() }

    /** The CVS root [error] carries, its own or that of a root failure in its cause chain. */
    private fun rootOf(error: Throwable): String? = (error as? CvsException)?.cvsRoot ?: badRootOf(error)

    /** The user-oriented text of the first error and how many more there are. */
    fun summary(errors: List<VcsException>): String {
        val first = errors.firstOrNull() ?: return ""
        val more = errors.size - 1
        return userOriented(first).message + if (more > 0) " ($more more error(s).)" else ""
    }

    /** The wording of a CVS root that cannot be used, by the reason its thrower gave. */
    private fun badRootText(failure: CvsRootException): String {
        val root = failure.cvsRoot
        return when (failure.reason) {
            Reason.EMPTY -> "The CVS root is empty. Enter it as $ROOT_FORM."
            Reason.METHOD -> "The CVS root $root is not valid: the connection method is missing or not supported. " +
                "Use :pserver:, :ext: or :ssh:, for example $ROOT_FORM."
            Reason.ADDRESS -> "The CVS root $root is not valid: the user, host or repository path cannot be read. " +
                "Enter it as $ROOT_FORM."
            Reason.LOCAL -> "The CVS root $root is a local repository, which LibreCVS does not support. Use a " +
                ":pserver:, :ext: or :ssh: root."
            null -> "The CVS root is not valid: ${libraryText(failure)}. Enter it as $ROOT_FORM."
        }
    }

    /** [cvsRoot] with its password replaced by `***`, for a log line or a message. */
    @JvmStatic
    fun rootWithoutPassword(cvsRoot: String): String = masked(cvsRoot, secrets(cvsRoot))

    /**
     * [text] with the password of [cvsRoot] replaced wherever the root, or only its part with the password, is quoted.
     */
    private fun hide(cvsRoot: String?, text: String): String {
        if (cvsRoot == null) return text
        val secrets = secrets(cvsRoot)
        if (secrets.isEmpty()) return text
        val masked = masked(cvsRoot, secrets)
        var result = text.replace(cvsRoot, masked)
        if (cvsRoot.trim() != cvsRoot) result = result.replace(cvsRoot.trim(), masked.trim())
        for (secret in secrets) {
            if (secret.end == secret.start) continue
            result = result.replace(
                cvsRoot.substring(secret.quoteStart, secret.quoteEnd),
                cvsRoot.substring(secret.quoteStart, secret.start) + MASK + cvsRoot.substring(secret.end, secret.quoteEnd),
            )
        }
        return result
    }

    private fun masked(cvsRoot: String, secrets: List<Secret>): String =
        secrets.foldRight(cvsRoot) { secret, root -> root.replaceRange(secret.start, secret.end, MASK) }

    /**
     * Where the passwords of [cvsRoot] stand, in order: the `password=` method parameters and the password after the
     * user. A password may hold any character, so its end is ambiguous: the latest possible end is taken, which hides
     * more of the root rather than less.
     */
    private fun secrets(cvsRoot: String): List<Secret> {
        val secrets = ArrayList<Secret>()
        val begin = cvsRoot.indexOfFirst { !it.isWhitespace() }
        if (begin < 0) return secrets
        var userStart = begin
        if (cvsRoot[begin] == ':') {
            val methodEnd = cvsRoot.indexOf(':', begin + 1)
            if (methodEnd < 0) return secrets
            val method = cvsRoot.substring(begin + 1, methodEnd)
            if (method.substringBefore(';') in LOCAL_METHODS) return secrets
            userStart = methodEnd + 1
            if (';' in method) {
                for (parameter in PASSWORD_PARAMETER.findAll(cvsRoot, begin)) {
                    val start = parameter.range.last + 1
                    if (start < userStart && secrets.isNotEmpty()) continue
                    val end = NEXT_PARAMETER.find(cvsRoot, start)?.range?.first ?: lastColon(cvsRoot, start)
                    secrets.add(Secret(parameter.range.first + 1, start, end, end))
                    userStart = maxOf(userStart, end)
                }
                // The parameters end at a colon: the user cannot start inside a hidden parameter.
                if (secrets.isNotEmpty() && userStart < cvsRoot.length && cvsRoot[userStart] == ':') userStart++
            }
        } else if (DRIVE_PATH.matchesAt(cvsRoot, begin)) {
            return secrets
        }
        val colon = cvsRoot.indexOf(':', userStart)
        val firstAt = cvsRoot.indexOf('@', userStart)
        // user@host:/path has its first colon after the @: there is no password.
        if (colon < 0 || firstAt < colon) return secrets
        // An @ in the path separates nothing, unless a host could follow it: then it may still belong to the password.
        val at = HOST_SEPARATOR.findAll(cvsRoot, colon).lastOrNull()?.range?.first ?: cvsRoot.lastIndexOf('@')
        secrets.add(Secret(userStart, colon + 1, at, at + 1))
        return secrets
    }

    /** The last colon of [cvsRoot] from [from] that is not the colon of a Windows drive; the end without one. */
    private fun lastColon(cvsRoot: String, from: Int): Int {
        var colon = cvsRoot.lastIndexOf(':')
        if (colon >= from + 2 && cvsRoot[colon - 2] == ':' && cvsRoot[colon - 1].isLetter()) colon -= 2
        return if (colon < from) cvsRoot.length else colon
    }

    /**
     * A password of a root: it stands at [start] until [end]; a text that quotes the root from [quoteStart] to
     * [quoteEnd] (the user and the @, or the parameter name) quotes the password too.
     */
    private data class Secret(val quoteStart: Int, val start: Int, val end: Int, val quoteEnd: Int)

    private const val MASK = "***"
    private val LOCAL_METHODS = setOf("local", "fork")
    private val DRIVE_PATH = Regex("""[A-Za-z]:[/\\]""")
    private val HOST_SEPARATOR = Regex("""@[A-Za-z0-9._-]+[:/]""")
    private val PASSWORD_PARAMETER = Regex(""";(proxy)?password=""")
    private val NEXT_PARAMETER =
        Regex(""";(username|password|hostname|port|proxy|proxyport|proxyuser|proxypassword|tunnel)=""")

    /** The error and its causes, outermost first. */
    private fun chain(error: Throwable): List<Throwable> =
        generateSequence(error) { it.cause.takeIf { cause -> cause !== it } }.take(MAX_DEPTH).toList()

    /** The kind and the outermost throwable of the chain that decided it (the error itself for the text rules). */
    private fun classified(chain: List<Throwable>, error: Throwable): Pair<Kind, Throwable> {
        fun first(vararg types: Class<out Throwable>) = chain.firstOrNull { t -> types.any { it.isInstance(t) } }

        first(CvsRootException::class.java)?.let { return Kind.BAD_ROOT to it }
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
    private fun ownText(error: Throwable): String {
        val message = error.message
        if (!message.isNullOrBlank() && !(error is VcsException && message == UNKNOWN_ERROR)) return message
        return ((error as? VcsException)?.cause ?: error).javaClass.simpleName
    }

    /** What the platform gives a [VcsException] made from a cause without a message. */
    private val UNKNOWN_ERROR: String by lazy { VcsException(Throwable()).message }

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
                // The user and the host stand before the path: an @ in the path separates nothing.
                val authority = rest.substringBefore('/')
                val at = authority.lastIndexOf('@')
                val user = if (at < 0) null else authority.substring(0, at).substringBefore(':').takeIf { it.isNotEmpty() }
                val host = authority.substring(at + 1).substringBefore(':')
                // One letter before the colon is a Windows drive of a local path, not a host.
                return if (host.length < 2) NONE else Target(host, user)
            }
        }
    }
}
