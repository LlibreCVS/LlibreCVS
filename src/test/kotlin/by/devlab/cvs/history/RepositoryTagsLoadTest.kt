package by.devlab.cvs.history

import by.devlab.cvs.branches.BranchFixtures
import by.devlab.cvs.CvsTestSession
import by.devlab.cvs.TestData
import com.intellij.cvsSupport2.changeBrowser.CvsChangeList
import com.intellij.notification.Notification
import com.intellij.notification.NotificationType
import com.intellij.notification.Notifications
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.ui.TestDialog
import com.intellij.openapi.ui.TestDialogManager
import com.intellij.testFramework.junit5.TestApplication
import com.intellij.testFramework.junit5.fixture.projectFixture
import com.intellij.testFramework.junit5.fixture.tempPathFixture
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.RegisterExtension
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Capability repository-tags, requirements "Tags are loaded with the history" and "Nothing looks untagged without
 * loaded tags" (design decisions 11, 12, 17a): the changesets are loaded the way the Repository view loads them from
 * the throwaway server, and the tags arrive through the background `rlog -h` of [RepositoryTags].
 */
@TestApplication
class RepositoryTagsLoadTest {

    companion object {
        @JvmField
        @RegisterExtension
        val session = CvsTestSession()
    }

    private val project = projectFixture(tempPathFixture(), openAfterCreation = true)

    private val tags: RepositoryTags get() = RepositoryTags.getInstance(project.get())

    private val root: String get() = session.server.cvsRoot("alice")

    @Test
    @DisplayName("Tags appear after loading")
    fun tagsAppearAfterLoading() {
        val copy = taggedModule("tags-load")
        tags.panelOpened(root)

        val changeset = changeset(copy, "edit of three files")

        // A file in a subdirectory and one removed into the Attic find their tags; a.txt carries none.
        assertEquals("GONE, TEST · 1 untagged", tags.rowText(changeset))
    }

    @Test
    @DisplayName("Tag put on the server by another user appears on the next load")
    fun tagPutByAnotherUserAppearsOnTheNextLoad() {
        val copy = taggedModule("tags-other")
        tags.panelOpened(root)
        changeset(copy, "edit of three files")

        session.server.cvs("rtag", "-r", "1.2", "PROD", "tags-other/a.txt")
        val changeset = changeset(copy, "edit of three files")

        assertEquals("GONE, PROD, TEST", tags.rowText(changeset))
    }

    @Test
    @DisplayName("No tag read without a Repository panel")
    fun noTagReadWithoutARepositoryPanel() {
        val copy = taggedModule("tags-nopanel")

        val changeset = changeset(copy, "edit of three files")

        // So nothing is shown for the root either (scenario "Nothing shown before the tags are loaded").
        assertEquals(0, tags.loadCount)
        assertEquals("", tags.rowText(changeset))
        assertFalse(changeset.fileRevisions.any { tags.isUntagged(changeset, it) }, "${changeset.fileRevisions}")
    }

    @Test
    @DisplayName("Failed tag read shows nothing")
    fun failedTagReadShowsNothing() {
        val copy = taggedModule("tags-failed")
        val changeset = changeset(copy, "edit of three files")
        val dialogs = AtomicInteger()
        val previous = TestDialogManager.setTestDialog(TestDialog { dialogs.incrementAndGet(); Messages.OK })
        try {
            tags.reload(changeset.environment, "no-such-module").get(60, TimeUnit.SECONDS)

            scenario("Failed tag read shows nothing (no tags loaded before)") {
                assertEquals(1, tags.loadCount)
                assertNull(tags.index(root))
                assertEquals("", tags.rowText(changeset))
            }

            tags.reload(changeset.environment, "tags-failed").get(60, TimeUnit.SECONDS)
            tags.reload(changeset.environment, "no-such-module").get(60, TimeUnit.SECONDS)

            scenario("Failed tag read shows nothing (tags loaded before stay)") {
                assertEquals("GONE, TEST · 1 untagged", tags.rowText(changeset))
            }
        } finally {
            TestDialogManager.setTestDialog(previous)
        }
        scenario("Failed tag read shows nothing (no dialog)") {
            assertEquals(0, dialogs.get())
        }
    }

    @Test
    @DisplayName("Tag loading failure offers Retry")
    fun tagLoadingFailureOffersRetry() {
        val copy = taggedModule("tags-retry")
        val changeset = changeset(copy, "edit of three files")
        val shown = CopyOnWriteArrayList<Notification>()
        val disposable = Disposer.newDisposable()
        project.get().messageBus.connect(disposable).subscribe(Notifications.TOPIC, object : Notifications {
            override fun notify(notification: Notification) {
                if (notification.groupId == "LibreCVS") shown += notification
            }
        })
        fun awaitShown(count: Int) {
            val deadline = System.currentTimeMillis() + 60_000
            while (shown.size < count && System.currentTimeMillis() < deadline) Thread.sleep(50)
            assertEquals(count, shown.size, "LibreCVS notifications: ${shown.map { it.content }}")
        }
        try {
            tags.reload(changeset.environment, "tags-late").get(60, TimeUnit.SECONDS)
            awaitShown(1)
            val first = shown.single()
            assertEquals(NotificationType.ERROR, first.type)
            assertEquals("Cannot load the CVS tags", first.title)
            assertTrue("tags-late" in first.content && "The CVS server reported:" in first.content, first.content)
            assertEquals(listOf("Retry", "Show Details"), first.actions.map { it.templateText })

            // Retry closes the notification and reads the tags of the same module again; that read fails too.
            val loads = tags.loadCount
            BranchFixtures.click(first, "Retry")
            assertTrue(first.isExpired, "the notification stays open")
            assertEquals(loads + 1, tags.loadCount)
            awaitShown(2)

            // A later failure for the same module replaces the notification of the earlier one.
            tags.reload(changeset.environment, "tags-late").get(60, TimeUnit.SECONDS)
            awaitShown(3)
            assertEquals(listOf(shown[2]), shown.filter { !it.isExpired })

            // Once the tags of the module are read, the notification of the earlier failure is closed.
            val seed = session.newDirectory("tags-late-seed")
            TestData.write(seed.resolve("a.txt"), "a\n".toByteArray())
            session.importModule("alice", seed, "tags-late")
            tags.reload(changeset.environment, "tags-late").get(60, TimeUnit.SECONDS)
            assertEquals(emptyList<Notification>(), shown.filter { !it.isExpired })
        } finally {
            Disposer.dispose(disposable)
        }
    }

    /** Runs the checks of [name], naming that scenario in any failure (test-diet-changesets design decision 5). */
    private fun scenario(name: String, checks: () -> Unit) {
        try {
            checks()
        } catch (e: Throwable) {
            throw AssertionError("$name: ${e.message}", e)
        }
    }

    /**
     * A module with `a.txt`, `dir/b.txt` and `gone.txt`, all three edited in one commit (revisions 1.2); `TEST` put on
     * `dir/b.txt` 1.2 and `GONE` on `gone.txt` 1.2 by the fixture's own client, then `gone.txt` removed.
     */
    private fun taggedModule(name: String): Path {
        val files = listOf("a.txt", "dir/b.txt", "gone.txt")
        val seed = session.newDirectory("$name-seed")
        files.forEach { TestData.write(seed.resolve(it), "$it\n".toByteArray()) }
        session.importModule("alice", seed, name)
        val copy = session.checkout("alice", name, session.newDirectory(name))
        session.mapToCvs(project.get(), copy)
        files.forEach { TestData.edit(copy.resolve(it), "edit\n".toByteArray()) }
        session.commit(project.get(), files.map { copy.resolve(it) }, "edit of three files")
        session.server.cvs("rtag", "-r", "1.2", "TEST", "$name/dir/b.txt")
        session.server.cvs("rtag", "-r", "1.2", "GONE", "$name/gone.txt")
        session.removeAndCommit(project.get(), copy.resolve("gone.txt"), "removal of gone")
        return copy
    }

    /** The changeset [message] of the working copy [copy], loaded as the Repository view loads it; tag reads awaited. */
    private fun changeset(copy: Path, message: String): CvsChangeList {
        val changesets = session.changesets(project.get(), copy)
        tags.awaitLoads()
        return changesets.singleOrNull { it.comment.trim() == message }
            ?: throw AssertionError("no single changeset '$message' in ${changesets.map { it.comment.trim() }}")
    }
}
