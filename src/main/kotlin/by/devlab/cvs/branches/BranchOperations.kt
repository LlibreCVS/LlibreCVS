package by.devlab.cvs.branches

import com.intellij.cvsSupport2.cvsExecution.CvsOperationActivity
import com.intellij.notification.NotificationGroupManager
import com.intellij.notification.NotificationType
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.diagnostic.ControlFlowException
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.progress.ProgressIndicator
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.progress.Task
import com.intellij.openapi.project.Project
import com.intellij.openapi.vcs.ProjectLevelVcsManager
import org.jetbrains.annotations.TestOnly
import java.util.concurrent.atomic.AtomicBoolean

/**
 * The one branch operation (switch, Back to Trunk, New Branch…) a project runs at a time (design decision 21): two
 * `cvs update` runs over one working copy would write `CVS/Entries` and `CVS/Tag` at the same time.
 */
@Service(Service.Level.PROJECT)
class BranchOperations(private val project: Project) {

    private val running = AtomicBoolean()

    /** Whether the last task queued as a branch operation can be cancelled; null before the first one. */
    @get:TestOnly
    @Volatile
    internal var lastCancellable: Boolean? = null

    /** Whether a branch operation is running. */
    val isRunning: Boolean get() = running.get()

    /**
     * Whether the IDE runs a background VCS operation (Update Project…). A branch operation does not count as one: the
     * IDE does not update the change list during such an operation, and a branch operation reads it (LocalChanges).
     */
    val isVcsBusy: Boolean get() = ProjectLevelVcsManager.getInstance(project).isBackgroundVcsOperationRunning

    /**
     * Marks an operation as running; false when one already runs or the IDE runs a background VCS operation, which
     * may write the same working copies.
     */
    fun tryStart(): Boolean = !isVcsBusy && running.compareAndSet(false, true)

    /** Marks the running operation as finished. */
    fun finish() {
        running.set(false)
    }

    /**
     * Runs [operation] in a background task titled [title] as the project's branch operation: held from now until the
     * task ends, also on a failure or cancel. While another one runs, nothing runs and a notification says so.
     */
    fun queue(title: String, cancellable: Boolean = false, operation: () -> Unit) {
        if (!queueIfIdle(title, cancellable, operation)) {
            val reason = if (isRunning) "A CVS branch operation is already running" else "Another VCS operation is running"
            NotificationGroupManager.getInstance().getNotificationGroup("LibreCVS")
                .createNotification(title, "$reason; nothing was changed.", NotificationType.WARNING)
                .notify(project)
        }
    }

    /**
     * Like [queue], but without a notification: false, and nothing run, while another operation runs. A [cancellable]
     * task shows a cancel button in its progress (cancellable-branch-operations decision 4).
     */
    fun queueIfIdle(title: String, cancellable: Boolean = false, operation: () -> Unit): Boolean {
        if (!tryStart()) return false
        lastCancellable = cancellable
        try {
            object : Task.Backgroundable(project, title, cancellable) {
                // One CVS activity for the whole operation: CVS root discovery does not start between the commands
                // of a switch or merge over several roots.
                override fun run(indicator: ProgressIndicator) {
                    val activity = CvsOperationActivity.begin(project)
                    try {
                        operation()
                    } catch (e: Throwable) {
                        if (e is ControlFlowException) throw e
                        // An unexpected failure (a bug, an unreadable admin file) is reported, not left to the IDE as
                        // its own error: the roots handled before it may already be on the target.
                        LOG.warn("$title failed", e)
                        NotificationGroupManager.getInstance().getNotificationGroup("LibreCVS")
                            .createNotification(
                                "$title failed: ${e.message ?: e.javaClass.simpleName}. " +
                                    "Roots handled before the failure may already be changed.",
                                NotificationType.ERROR,
                            )
                            .notify(project)
                    } finally {
                        activity.end()
                    }
                }

                override fun onFinished() = finish()
            }.queue()
        } catch (e: Throwable) {
            finish()
            throw e
        }
        return true
    }

    companion object {
        const val IN_PROGRESS = "CVS branch operation in progress…"
        const val VCS_IN_PROGRESS = "Another VCS operation in progress…"

        private val LOG = logger<BranchOperations>()

        fun getInstance(project: Project): BranchOperations = project.service()
    }
}

/**
 * Whether the progress of the operation running on this thread was cancelled: a cancel during a branch operation's
 * preparation skips its questions (cancellable-branch-operations decision 16).
 */
internal fun isCancelled(): Boolean = ProgressManager.getInstance().progressIndicator?.isCanceled == true
