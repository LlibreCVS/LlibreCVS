package by.devlab.cvs.errors

import com.intellij.cvsSupport2.errorHandling.CvsException
import com.intellij.openapi.vcs.VcsException

/**
 * An error whose message was rewritten for the user by [CvsErrorPresenter]. It keeps the cause of the [original]
 * error at the same depth, because upstream code tests `getCause() instanceof …`.
 */
interface UserOriented {
    val original: VcsException
}

/** The rewritten form of an error that carried a CVS root: still a [CvsException] with that root. */
class UserOrientedCvsException(message: String, override val original: CvsException) :
    CvsException(message, original.cause, original.cvsRoot), UserOriented

/**
 * The rewritten form of any other error. It is not a [CvsException]: the error tab offers Reconfigure CVS Root for
 * every `CvsException` and would do so here without a root.
 */
class UserOrientedVcsException(message: String, override val original: VcsException) :
    VcsException(message, original.cause), UserOriented
