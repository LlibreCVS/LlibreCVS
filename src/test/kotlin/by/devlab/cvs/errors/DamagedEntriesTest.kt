package by.devlab.cvs.errors

import by.devlab.cvs.branches.BranchFixtures
import com.intellij.notification.Notification
import com.intellij.notification.NotificationType
import com.intellij.notification.Notifications
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.util.Disposer
import com.intellij.testFramework.junit5.TestApplication
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import java.io.File
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * Capability error-reporting, requirement "A damaged CVS/Entries file is reported by a notification". The reader of
 * the file knows no project, so the notifications are collected from the application.
 */
@TestApplication
class DamagedEntriesTest {

    private val directory = File("C:\\work\\mod\\src")
    private val entriesPath = "CVS" + File.separatorChar + "Entries"
    private val shown = LinkedBlockingQueue<Notification>()
    private val raised = mutableListOf<Notification>()
    private val disposable = Disposer.newDisposable()

    @BeforeEach
    fun collectNotifications() {
        ApplicationManager.getApplication().messageBus.connect(disposable).subscribe(Notifications.TOPIC, object : Notifications {
            override fun notify(notification: Notification) {
                if (notification.groupId == "LibreCVS") shown += notification
            }
        })
    }

    @AfterEach
    fun closeNotifications() {
        Disposer.dispose(disposable)
        raised.forEach { it.expire() }
    }

    /** The next notification, which must come. */
    private fun next(): Notification =
        checkNotNull(shown.poll(60, TimeUnit.SECONDS)) { "no LibreCVS notification" }.also { raised += it }

    private fun assertNoMore() = assertTrue(shown.poll(1, TimeUnit.SECONDS) == null, "one notification too many")

    @Test
    @DisplayName("Damaged Entries raises one notification")
    fun damagedEntriesRaisesOneNotification() {
        DamagedEntries.report(directory, entriesPath, "garbage")
        DamagedEntries.report(directory, entriesPath, "garbage")

        val notification = next()
        assertNoMore()
        assertEquals(NotificationType.ERROR, notification.type)
        assertEquals("Damaged CVS/Entries file", notification.title)
        for (part in listOf(directory.absolutePath, "is damaged", "check the directory out again")) {
            assertTrue(part in notification.content, notification.content)
        }
        assertEquals(listOf("Show Details"), notification.actions.map { it.templateText })

        val details = mutableListOf<String>()
        val previous = CvsErrorNotifier.showDetails
        CvsErrorNotifier.showDetails = { _, text -> details += text }
        try {
            BranchFixtures.click(notification, "Show Details")
        } finally {
            CvsErrorNotifier.showDetails = previous
        }
        assertEquals(listOf("garbage"), details)
    }

    @Test
    @DisplayName("Damaged Entries is reported again after the notification is closed")
    fun damagedEntriesIsReportedAgainAfterTheNotificationIsClosed() {
        DamagedEntries.report(directory, entriesPath, "garbage")
        val first = next()
        first.expire()

        DamagedEntries.report(directory, entriesPath, "garbage")

        assertNotSame(first, next())
        assertNoMore()
    }

    @Test
    @DisplayName("Each damaged directory gets its own notification")
    fun eachDamagedDirectoryGetsItsOwnNotification() {
        // Review focus: the open notification of one directory does not silence another, and a closed one is forgotten.
        val other = File("C:\\work\\mod\\test")
        DamagedEntries.report(directory, entriesPath, "garbage")
        DamagedEntries.report(other, entriesPath, "rubbish")

        val both = listOf(next(), next())
        assertNoMore()
        assertTrue(both.any { directory.absolutePath in it.content } && both.any { other.absolutePath in it.content }, "$both")

        both.forEach { it.expire() }
        assertEquals(0, DamagedEntries.openCount())
    }
}
