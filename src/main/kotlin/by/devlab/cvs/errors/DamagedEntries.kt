package by.devlab.cvs.errors

import com.intellij.notification.Notification
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/**
 * Reports a `CVS/Entries` file that cannot be read. The failure comes from background reads of the working copy and
 * repeats on every read, so it is a notification, one per directory while it is open, and not a modal dialog.
 */
object DamagedEntries {

    const val TITLE: String = "Damaged CVS/Entries file"

    /** The open notification of each directory, by absolute path; a closed one is removed. */
    private val open = ConcurrentHashMap<String, Notification>()

    /**
     * Raises the notification for [directory] whose Entries file ([relativePath], with [content]) is damaged, unless
     * one for that directory is still open. The reader of the file knows no project, so the notification is
     * application-wide.
     */
    @JvmStatic
    fun report(directory: File, relativePath: String, content: String) {
        val key = directory.absolutePath
        val text = text(key, relativePath)
        var raised: Notification? = null
        open.compute(key) { _, shown ->
            if (shown != null && !shown.isExpired) shown
            else CvsErrorNotifier.notification(TITLE, text, details = content).also { raised = it }
        }
        val notification = raised ?: return
        notification.whenExpired { open.remove(key, notification) }
        CvsErrorNotifier.logDetails(TITLE, text, content)
        notification.notify(null)
    }

    internal fun openCount(): Int = open.size

    private fun text(directory: String, relativePath: String): String = "The file $relativePath in $directory is " +
        "damaged, so the CVS state of the files in this directory is unknown. Restore the file from a backup, or check " +
        "the directory out again and copy your changed files into it."
}
