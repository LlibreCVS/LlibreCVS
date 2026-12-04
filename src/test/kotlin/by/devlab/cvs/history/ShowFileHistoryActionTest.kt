package by.devlab.cvs.history

import by.devlab.cvs.CvsTestSession
import by.devlab.cvs.TestData
import com.intellij.cvsSupport2.CvsVcs2
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.actionSystem.impl.SimpleDataContext
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.vcs.AbstractVcs
import com.intellij.openapi.vcs.AbstractVcsHelper
import com.intellij.openapi.vcs.FilePath
import com.intellij.openapi.vcs.VcsDataKeys
import com.intellij.openapi.vcs.VcsKey
import com.intellij.openapi.vcs.changes.Change
import com.intellij.openapi.vcs.history.VcsHistoryProvider
import com.intellij.openapi.vcs.impl.AbstractVcsHelperImpl
import com.intellij.testFramework.TestActionEvent
import com.intellij.testFramework.junit5.TestApplication
import com.intellij.testFramework.junit5.fixture.projectFixture
import com.intellij.testFramework.junit5.fixture.tempPathFixture
import com.intellij.testFramework.replaceService
import com.intellij.testFramework.runInEdtAndWait
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.RegisterExtension
import java.nio.file.Path

/**
 * Capability repository-tags, requirement "Show History of a changed file" (design decision 9): the action of the
 * changed-files tree of a commit loaded from the throwaway server.
 */
@TestApplication
class ShowFileHistoryActionTest {

    companion object {
        @JvmField
        @RegisterExtension
        val session = CvsTestSession()
    }

    private val project = projectFixture(tempPathFixture(), openAfterCreation = true)

    @Test
    @DisplayName("Show History opens the file's history; Show History disabled for several files; Show History hidden for another VCS")
    fun showHistory() {
        val copy = module("history")
        val changes = changes(copy)
        val change = changes.single { it.afterRevision!!.file.name == "a.txt" }
        val opened = recordHistories()

        scenario("Show History opens the file's history") {
            val event = event(arrayOf(change))
            ShowFileHistoryAction().update(event)
            runInEdtAndWait { ShowFileHistoryAction().actionPerformed(event(arrayOf(change))) }

            assertTrue(event.presentation.isEnabledAndVisible)
            val (provider, path) = opened.single()
            assertSame(CvsVcs2.getInstance(project.get()).vcsHistoryProvider, provider)
            assertEquals(copy.resolve("a.txt").toFile().canonicalFile, path.ioFile.canonicalFile)
        }
        scenario("Show History disabled for several files") {
            val event = event(changes.toTypedArray())
            ShowFileHistoryAction().update(event)

            assertFalse(event.presentation.isEnabled)
        }
        scenario("Show History hidden for another VCS") {
            val event = event(arrayOf(change), VcsKey("Git"))
            ShowFileHistoryAction().update(event)

            assertFalse(event.presentation.isVisible)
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

    private fun event(changes: Array<Change>, vcs: VcsKey = CvsVcs2.getKey()) =
        TestActionEvent.createTestEvent(
            SimpleDataContext.builder()
                .add(CommonDataKeys.PROJECT, project.get())
                .add(VcsDataKeys.SELECTED_CHANGES, changes)
                .add(VcsDataKeys.VCS, vcs)
                .build(),
        )

    /** A module with `a.txt` and `b.txt`, both edited in one commit, checked out and mapped to CVS. */
    private fun module(name: String): Path {
        val seed = session.newDirectory("$name-seed")
        listOf("a.txt", "b.txt").forEach { TestData.write(seed.resolve(it), "$it\n".toByteArray()) }
        session.importModule("alice", seed, name)
        val copy = session.checkout("alice", name, session.newDirectory(name))
        session.mapToCvs(project.get(), copy)
        listOf("a.txt", "b.txt").forEach { TestData.edit(copy.resolve(it), "edit\n".toByteArray()) }
        session.commit(project.get(), listOf(copy.resolve("a.txt"), copy.resolve("b.txt")), "edit of two files")
        return copy
    }

    private fun changes(copy: Path): List<Change> =
        session.changesets(project.get(), copy).single { it.comment.trim() == "edit of two files" }.changes.toList()

    /** The file histories opened from now on: the IDE's VCS helper is replaced by one that records them. */
    private fun recordHistories(): MutableList<Pair<VcsHistoryProvider, FilePath>> {
        val project = project.get()
        val opened = mutableListOf<Pair<VcsHistoryProvider, FilePath>>()
        val recorder = object : AbstractVcsHelperImpl(project) {
            override fun showFileHistory(historyProvider: VcsHistoryProvider, path: FilePath, vcs: AbstractVcs) {
                opened += historyProvider to path
            }
        }
        val disposable = Disposer.newDisposable()
        Disposer.register(project, disposable)
        project.replaceService(AbstractVcsHelper::class.java, recorder, disposable)
        return opened
    }
}
