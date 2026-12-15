package by.devlab.cvs.errors

import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.Messages

/**
 * The plain error dialogs outside the stock executor (wizards, settings, baseline actions, tag chooser): the dialog
 * shows the user-oriented text, and the technical text of the failure goes to the IDE log.
 */
object CvsErrorDialogs {

    const val LOGIN_TITLE: String = "CVS Login"

    /** Opens the dialog with (project, text, title); tests replace it, since a title cannot be read from a `TestDialog`. */
    @Volatile
    internal var showDialog: (Project?, String, String) -> Unit =
        { project, text, title -> Messages.showErrorDialog(project, text, title) }

    /** Shows [text] under [title] and writes the details of [error] to the IDE log. Call it on the EDT. */
    @JvmStatic
    @JvmOverloads
    fun show(project: Project?, title: String, text: String, error: Throwable? = null) {
        if (error != null) log(title, text, error)
        showDialog(project, text, title)
    }

    /** Writes the details of [error] to the IDE log, for a caller that shows [text] in a dialog of its own. */
    @JvmStatic
    @JvmOverloads
    fun log(title: String, text: String, error: Throwable, cvsRoot: String? = null) {
        LOG.warn("$title: $text\n${CvsErrorPresenter.details(error, cvsRoot)}")
    }

    private val LOG = logger<CvsErrorDialogs>()
}
