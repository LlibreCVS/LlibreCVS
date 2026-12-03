package by.devlab.cvs.branches

import com.intellij.cvsSupport2.cvsExecution.CvsOperationExecutor
import com.intellij.cvsSupport2.cvsExecution.CvsOperationExecutorCallback
import com.intellij.cvsSupport2.cvshandlers.CvsHandler
import com.intellij.cvsSupport2.cvsoperations.cvsMessages.CvsMessagesAdapter
import com.intellij.cvsSupport2.cvsoperations.cvsMessages.MessageEvent
import com.intellij.notification.NotificationAction
import com.intellij.notification.NotificationGroupManager
import com.intellij.notification.NotificationType
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.progress.EmptyProgressIndicator
import com.intellij.openapi.progress.ProcessCanceledException
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.text.StringUtil
import com.intellij.openapi.vcs.changes.VcsDirtyScopeManager
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VfsUtil
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicInteger

/** Runs OpenCVS handlers for the branch actions without a CVS tab or error dialogs (design decision 14). */
internal object CvsRunner {

    /** The error of a run in which no CVS command started. */
    const val DID_NOT_RUN = "CVS command did not run: the CVS root is offline or the login failed (CVS > Toggle Offline Mode)"

    /**
     * Runs [handler] synchronously on the calling thread (never the UI thread) and returns the first CVS error, or null
     * when it succeeded. Warnings (e.g. a merge conflict) and errors [ignored] accepts are not errors. A run in which no
     * CVS command started is an error too: OpenCVS skips the command of an offline root, or after a failed login,
     * without recording one. A cancelled run throws [ProcessCanceledException].
     */
    fun run(
        project: Project,
        handler: CvsHandler,
        ignored: (String) -> Boolean = { false },
        onMessage: (String) -> Unit = {},
    ): String? {
        val started = AtomicInteger()
        handler.addCvsListener(object : CvsMessagesAdapter() {
            // OpenCVS fires it once per command, after the login.
            override fun commandStarted(command: String) {
                started.incrementAndGet()
            }

            // cvs 1.11 sends its "NOT MOVING" warnings as ordinary (M) lines, not on the error stream.
            override fun addMessage(event: MessageEvent) {
                if (event.message.isNotBlank()) onMessage(event.message)
            }
        })
        val executor = CvsOperationExecutor(false, project, ModalityState.nonModal())
        executor.setShowErrors(false)
        executor.setIsQuietOperation(true)
        val perform = { executor.performActionSync(handler, CvsOperationExecutorCallback.EMPTY) }
        if (ProgressManager.getInstance().progressIndicator == null) {
            ProgressManager.getInstance().runProcess(perform, EmptyProgressIndicator())
        } else {
            perform()
        }
        if (executor.result.isCanceled) throw ProcessCanceledException()
        val errors = executor.result.errors.filter { !it.isWarning && !ignored(it.message.orEmpty()) }
        if (errors.isEmpty()) return if (started.get() == 0 && executor.result.errors.isEmpty()) DID_NOT_RUN else null
        return errors.joinToString("; ") { error -> error.message?.takeIf { it.isNotBlank() } ?: error.toString() }
    }

    /** Reloads the working copy [root] from disk and marks it dirty for the change list. */
    fun refresh(project: Project, root: Path) {
        val dir = LocalFileSystem.getInstance().refreshAndFindFileByNioFile(root) ?: return
        VfsUtil.markDirtyAndRefresh(false, true, true, dir)
        if (!project.isDisposed) VcsDirtyScopeManager.getInstance(project).dirDirtyRecursively(dir)
    }

    /** Opens the branch popup for Show Merge; tests replace it, since a headless test cannot show a popup. */
    internal var showPopup: (Project) -> Unit = { BranchPopup.show(it, null) }

    /** Shows [report] as one notification of the plugin's group (design decision 9). */
    fun notify(project: Project, report: BranchReport) {
        val type = when {
            report.failed.isNotEmpty() -> NotificationType.ERROR
            report.conflicts.isNotEmpty() -> NotificationType.WARNING
            else -> NotificationType.INFORMATION
        }
        val notification = NotificationGroupManager.getInstance().getNotificationGroup("LibreCVS")
            .createNotification(report.title, StringUtil.escapeXmlEntities(report.text()).replace("\n", "<br>"), type)
        for (action in report.actions) {
            when (action) {
                is ReportAction.ResolveConflicts -> notification.addAction(NotificationAction.create("Resolve Conflicts…") { _, _ -> })
                is ReportAction.BackToTrunk -> notification.addAction(NotificationAction.create("Back to Trunk") { _, _ -> })
                ReportAction.ShowMerge -> notification.addAction(NotificationAction.create("Show Merge") { _, _ -> })
            }
        }
        notification.notify(project)
    }
}
