package by.devlab.cvs.errors

import com.intellij.notification.Notification
import com.intellij.notification.NotificationAction
import com.intellij.notification.NotificationGroupManager
import com.intellij.notification.NotificationType
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.ide.CopyPasteManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.util.text.StringUtil
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTextArea
import java.awt.Dimension
import java.awt.datatransfer.StringSelection
import java.awt.event.ActionEvent
import java.util.concurrent.atomic.AtomicBoolean
import javax.swing.AbstractAction
import javax.swing.Action
import javax.swing.JComponent

/** Builds the LibreCVS notifications of a failure: the user-oriented text, with Retry and Show Details where given. */
object CvsErrorNotifier {

    const val RETRY = "Retry"
    const val SHOW_DETAILS = "Show Details"

    /** Opens the window with the technical text; tests replace it, since a headless test cannot show a dialog. */
    @Volatile
    internal var showDetails: (Project?, String) -> Unit = { project, details -> CvsErrorDetailsDialog(project, details).show() }

    /**
     * A notification of the group "LibreCVS" with [text] as plain text. [retry] adds the action "Retry", which closes
     * the notification and then runs [retry]; a second use of it does nothing. [details] (the technical text) adds
     * "Show Details".
     */
    @JvmStatic
    @JvmOverloads
    fun notification(
        title: String,
        text: String,
        details: String? = null,
        type: NotificationType = NotificationType.ERROR,
        retry: (() -> Unit)? = null,
    ): Notification {
        val notification = NotificationGroupManager.getInstance().getNotificationGroup("LibreCVS")
            .createNotification(title, StringUtil.escapeXmlEntities(text).replace("\n", "<br>"), type)
        if (retry != null) {
            val used = AtomicBoolean()
            notification.addAction(object : NotificationAction(RETRY) {
                override fun actionPerformed(e: AnActionEvent, shown: Notification) {
                    if (!used.compareAndSet(false, true)) return
                    shown.expire()
                    retry()
                }
            })
        }
        if (details != null) {
            notification.addAction(NotificationAction.create(SHOW_DETAILS) { e, _ -> showDetails(e.project, details) })
        }
        return notification
    }

    /** Shows the notification of [notification] in [project] and writes [details] to the IDE log. */
    @JvmStatic
    @JvmOverloads
    fun notify(
        project: Project?,
        title: String,
        text: String,
        details: String? = null,
        type: NotificationType = NotificationType.ERROR,
        retry: (() -> Unit)? = null,
    ): Notification {
        return notification(title, text, details, type, retry).also { notify(project, it, details) }
    }

    /** Shows a [notification] built by [notification] in [project] and writes [details] to the IDE log. */
    fun notify(project: Project?, notification: Notification, details: String?) {
        if (details != null) LOG.warn("${notification.title}: ${StringUtil.unescapeXmlEntities(notification.content)}\n$details")
        notification.notify(project)
    }

    private val LOG = logger<CvsErrorNotifier>()
}

/** The window of Show Details: the technical text of a failure, read-only, with a Copy button. */
internal class CvsErrorDetailsDialog(project: Project?, private val details: String) : DialogWrapper(project) {

    init {
        title = "CVS Error Details"
        setCancelButtonText("Close")
        init()
    }

    override fun createCenterPanel(): JComponent {
        val area = JBTextArea(details).apply {
            isEditable = false
            caretPosition = 0
        }
        return JBScrollPane(area).apply { preferredSize = Dimension(700, 300) }
    }

    override fun createActions(): Array<Action> = arrayOf(
        object : AbstractAction("Copy") {
            override fun actionPerformed(e: ActionEvent) = CopyPasteManager.getInstance().setContents(StringSelection(details))
        },
        cancelAction,
    )
}
