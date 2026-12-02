package by.devlab.cvs.branches

import com.intellij.cvsSupport2.cvsExecution.CvsOperationActivity
import com.intellij.notification.NotificationGroupManager
import com.intellij.notification.NotificationType
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.progress.ProgressIndicator
import com.intellij.openapi.progress.Task
import com.intellij.openapi.project.Project
import java.util.concurrent.atomic.AtomicBoolean

/**
 * The one branch operation (switch, Back to Trunk, New Branch…) a project runs at a time (design decision 21): two
 * `cvs update` runs over one working copy would write `CVS/Entries` and `CVS/Tag` at the same time.
 */
@Service(Service.Level.PROJECT)
class BranchOperations(private val project: Project) {

    private val running = AtomicBoolean()

    /** Whether a branch operation is running. */
    val isRunning: Boolean get() = running.get()

    /** Marks an operation as running; false when one already runs. */
    fun tryStart(): Boolean = running.compareAndSet(false, true)

    /** Marks the running operation as finished. */
    fun finish() {
        running.set(false)
    }

    /**
     * Runs [operation] in a background task titled [title] as the project's branch operation: held from now until the
     * task ends, also on a failure or cancel. While another one runs, nothing runs and a notification says so.
     */
    fun queue(title: String, operation: () -> Unit) {
        if (!queueIfIdle(title, operation)) {
            NotificationGroupManager.getInstance().getNotificationGroup("LibreCVS")
                .createNotification(title, "A CVS branch operation is already running; nothing was changed.", NotificationType.WARNING)
                .notify(project)
        }
    }

    /** Like [queue], but without a notification: false, and nothing run, while another operation runs. */
    fun queueIfIdle(title: String, operation: () -> Unit): Boolean {
        if (!tryStart()) return false
        try {
            object : Task.Backgroundable(project, title, false) {
                // One CVS activity for the whole operation: CVS root discovery does not start between the commands
                // of a switch or merge over several roots.
                override fun run(indicator: ProgressIndicator) {
                    val activity = CvsOperationActivity.begin(project)
                    try {
                        operation()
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

        fun getInstance(project: Project): BranchOperations = project.service()
    }
}
