package by.devlab.cvs.history

import by.devlab.cvs.CvsTestSession
import by.devlab.cvs.TestData
import by.devlab.cvs.branches.BranchFixtures.refreshed
import com.intellij.cvsSupport2.changeBrowser.CvsChangeList
import com.intellij.cvsSupport2.connections.CvsConnectionSettings
import com.intellij.notification.Notification
import com.intellij.notification.NotificationType
import com.intellij.notification.Notifications
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.actionSystem.impl.SimpleDataContext
import com.intellij.openapi.ide.CopyPasteManager
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.vcs.VcsDataKeys
import com.intellij.openapi.vcs.versionBrowser.CommittedChangeList
import com.intellij.openapi.vcs.versionBrowser.CommittedChangeListImpl
import com.intellij.testFramework.TestActionEvent
import com.intellij.testFramework.junit5.TestApplication
import com.intellij.testFramework.junit5.fixture.projectFixture
import com.intellij.testFramework.junit5.fixture.tempPathFixture
import com.intellij.testFramework.runInEdtAndWait
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.RegisterExtension
import java.awt.datatransfer.DataFlavor
import java.awt.datatransfer.StringSelection
import java.nio.file.Path
import java.util.Date
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * Capability repository-tags, requirement "Copy File List of a changeset": the action runs against changesets loaded
 * from the throwaway server, with the week tag fixed to `D502026`.
 */
@TestApplication
class CopyFileListActionTest {

    companion object {
        @JvmField
        @RegisterExtension
        val session = CvsTestSession()

        private const val WEEK = "D502026"
        private const val MARKER = "nothing copied yet"
    }

    private val project = projectFixture(tempPathFixture(), openAfterCreation = true)

    @Test
    @DisplayName("Copy File List loads missing tags first")
    fun copyFileListLoadsMissingTagsFirst() {
        val changeset = taggedChangeset("copy-list")
        val tags = RepositoryTags.getInstance(project.get())
        assertNull(tags.index(changeset.environment.cvsRootAsString))

        val text = perform(changeset)

        assertEquals(
            "/copy-list/src/App.txt\n/copy-list/src/Login.txt\n/copy-list/Main.txt\n\n" +
                "Not tagged $WEEK:\n/copy-list/src/Login.txt\n/copy-list/Main.txt",
            text,
        )
        assertTrue(tags.index(changeset.environment.cvsRootAsString)!!.covers("copy-list/Main.txt"))
    }

    @Test
    @DisplayName("Copy File List with unreadable tags")
    fun copyFileListWithUnreadableTags() {
        val changeset = taggedChangeset("copy-offline")
        // The plugin takes a root offline when the user cancels a login; no tag can be read then.
        val settings = changeset.environment as CvsConnectionSettings
        settings.setOffline(true)
        val shown = LinkedBlockingQueue<Notification>()
        val disposable = Disposer.newDisposable()
        try {
            project.get().messageBus.connect(disposable).subscribe(Notifications.TOPIC, object : Notifications {
                override fun notify(notification: Notification) {
                    if (notification.groupId == "LibreCVS") shown += notification
                }
            })

            val text = perform(changeset)

            assertEquals("/copy-offline/src/App.txt\n/copy-offline/src/Login.txt\n/copy-offline/Main.txt", text)
            val notification = checkNotNull(shown.poll(60, TimeUnit.SECONDS)) { "no LibreCVS notification" }
            assertEquals(NotificationType.WARNING, notification.type)
            assertTrue("incomplete" in notification.content, notification.content)
        } finally {
            settings.setOffline(false)
            Disposer.dispose(disposable)
        }
    }

    @Test
    @DisplayName("Copy File List enablement")
    fun copyFileListEnablement() {
        val changeset = taggedChangeset("copy-enable")
        val other = CommittedChangeListImpl("other", "other VCS", "bob", 1, Date(), emptyList())

        assertEquals(true to true, presentation(changeset))
        assertEquals(true to true, presentation(changeset, changeset))
        assertFalse(presentation(other).first)
        assertFalse(presentation(changeset, other).first)
    }

    @Test
    @DisplayName("Copy File List unites several changesets")
    fun copyFileListUnitesSeveralChangesets() {
        val (first, second) = twoChangesets("copy-union")

        val text = perform(first, second)

        assertEquals(
            "/copy-union/src/App.txt\n/copy-union/src/Login.txt\n/copy-union/Main.txt\n\n" +
                "Not tagged $WEEK:\n/copy-union/src/Login.txt\n/copy-union/Main.txt",
            text,
        )
    }

    /**
     * A module [name] with `Main.txt`, `src/App.txt` and `src/Login.txt` checked out into the project's base
     * directory; a first commit edits `Main.txt` and `src/App.txt` (revisions 1.2), a second one `Main.txt` (1.3) and
     * `src/Login.txt` (1.2); [WEEK] is put on `src/App.txt` 1.2 and `Main.txt` 1.2 only. Returns both changesets.
     */
    private fun twoChangesets(name: String): Pair<CvsChangeList, CvsChangeList> {
        val files = listOf("Main.txt", "src/App.txt", "src/Login.txt")
        val seed = session.newDirectory("$name-seed")
        files.forEach { TestData.write(seed.resolve(it), "$it\n".toByteArray()) }
        session.importModule("alice", seed, name)
        val copy = session.checkout("alice", name, Path.of(project.get().basePath!!))
        session.mapToCvs(project.get(), copy)
        val firstFiles = listOf("Main.txt", "src/App.txt").map { copy.resolve(it) }
        firstFiles.forEach { TestData.edit(it, "first\n".toByteArray()) }
        session.commit(project.get(), firstFiles, "first of two")
        val secondFiles = listOf("Main.txt", "src/Login.txt").map { copy.resolve(it) }
        secondFiles.forEach { TestData.edit(it, "second\n".toByteArray()) }
        session.commit(project.get(), secondFiles, "second of two")
        session.server.cvs("rtag", "-r", "1.2", WEEK, "$name/src/App.txt")
        session.server.cvs("rtag", "-r", "1.2", WEEK, "$name/Main.txt")
        refreshed(project.get())
        val changesets = session.changesets(project.get(), copy)
        val first = changesets.single { it.comment.trim() == "first of two" }
        return first to changesets.single { it.comment.trim() == "second of two" }
    }

    /**
     * A module [name] with `Main.txt`, `src/App.txt` and `src/Login.txt` checked out into the project's base
     * directory, all three edited in one commit (revisions 1.2); [WEEK] put on `src/App.txt` 1.2 and on
     * `src/Login.txt` 1.1, `TEST` on `Main.txt` 1.2. Returns that commit's changeset.
     */
    private fun taggedChangeset(name: String): CvsChangeList {
        val files = listOf("Main.txt", "src/App.txt", "src/Login.txt")
        val seed = session.newDirectory("$name-seed")
        files.forEach { TestData.write(seed.resolve(it), "$it\n".toByteArray()) }
        session.importModule("alice", seed, name)
        val copy = session.checkout("alice", name, Path.of(project.get().basePath!!))
        session.mapToCvs(project.get(), copy)
        files.forEach { TestData.edit(copy.resolve(it), "edit\n".toByteArray()) }
        session.commit(project.get(), files.map { copy.resolve(it) }, "edit of three files")
        session.server.cvs("rtag", "-r", "1.2", WEEK, "$name/src/App.txt")
        session.server.cvs("rtag", "-r", "1.1", WEEK, "$name/src/Login.txt")
        session.server.cvs("rtag", "-r", "1.2", "TEST", "$name/Main.txt")
        refreshed(project.get())
        return session.changesets(project.get(), copy).single { it.comment.trim() == "edit of three files" }
    }

    /** Whether the action is visible and enabled with [changesets] selected. */
    private fun presentation(vararg changesets: CommittedChangeList): Pair<Boolean, Boolean> {
        val action = CopyFileListAction { WEEK }
        val event = TestActionEvent.createTestEvent(action, context(*changesets))
        action.update(event)
        return event.presentation.isVisible to event.presentation.isEnabled
    }

    /** Runs the action on [changesets] and returns the text it put into the clipboard. */
    private fun perform(vararg changesets: CvsChangeList): String {
        val clipboard = CopyPasteManager.getInstance()
        clipboard.setContents(StringSelection(MARKER))
        val action = CopyFileListAction { WEEK }
        runInEdtAndWait { action.actionPerformed(TestActionEvent.createTestEvent(action, context(*changesets))) }
        val deadline = System.currentTimeMillis() + 120_000
        while (System.currentTimeMillis() < deadline) {
            val text = clipboard.getContents<String>(DataFlavor.stringFlavor)
            if (text != null && text != MARKER) return text
            Thread.sleep(100)
        }
        throw AssertionError("nothing was copied")
    }

    private fun context(vararg changesets: CommittedChangeList) = SimpleDataContext.builder()
        .add(CommonDataKeys.PROJECT, project.get())
        .add(VcsDataKeys.CHANGE_LISTS, arrayOf(*changesets))
        .build()
}
