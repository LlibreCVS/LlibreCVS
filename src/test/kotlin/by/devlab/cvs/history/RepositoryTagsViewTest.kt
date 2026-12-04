package by.devlab.cvs.history

import com.intellij.cvsSupport2.changeBrowser.CvsChangeList
import com.intellij.cvsSupport2.changeBrowser.CvsCommittedChangesProvider
import com.intellij.cvsSupport2.config.CvsApplicationLevelConfiguration
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.vcs.changes.committed.ChangeListFilteringStrategy
import com.intellij.openapi.vcs.changes.committed.CommittedChangeListDecorator
import com.intellij.openapi.vcs.changes.committed.CommittedChangeListsListener
import com.intellij.openapi.vcs.changes.committed.CommittedChangesFilterKey
import com.intellij.openapi.vcs.changes.committed.DecoratorManager
import com.intellij.testFramework.junit5.TestApplication
import com.intellij.testFramework.junit5.fixture.projectFixture
import com.intellij.testFramework.junit5.fixture.tempPathFixture
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream

/**
 * Capability repository-tags, requirements "Tags column" and "Changed files show the tags of their revision" (design
 * decisions 6-8): changesets built the way the committed-changes cache reads them, with tags put into
 * [RepositoryTags] by hand.
 */
@TestApplication
class RepositoryTagsViewTest {

    private val project = projectFixture(tempPathFixture(), openAfterCreation = true)

    private val tags: RepositoryTags get() = RepositoryTags.getInstance(project.get())

    @Test
    @DisplayName("Tags column matches the row")
    fun tagsColumnMatchesTheRow() {
        val changeset = changeset(file("m/a.txt", "1.2"), file("m/b.txt", "1.3"))
        tags.put(root(changeset), TagIndex.build(mapOf("m/a.txt" to listOf("TEST" to "1.2"))))

        val column = CvsCommittedChangesProvider(project.get()).columns.single { it.title == "Tags" }

        @Suppress("UNCHECKED_CAST")
        assertEquals("TEST · 1 untagged", (column as com.intellij.openapi.vcs.ChangeListColumn<CvsChangeList>).getValue(changeset))
    }

    @Test
    @DisplayName("The row decorator paints the row text, and nothing for an empty one")
    fun rowDecoratorPaintsTheRowText() {
        val tagged = changeset(file("m/a.txt", "1.2"))
        val other = changeset(file("m/gone.txt", "1.2", "dead"))
        tags.put(root(tagged), TagIndex.build(mapOf("m/a.txt" to listOf("TEST" to "1.2"))))

        val decorator = TagRowDecorator(project.get())

        assertEquals("TEST", (decorator.decorate(tagged) as TagRowDecorator.TextIcon).text)
        assertTrue(decorator.decorate(tagged)!!.iconWidth > 0)
        assertNull(decorator.decorate(other))
    }

    @Test
    @DisplayName("The Repository panel installs the row decorator, repaints on new tags and removes it on dispose")
    fun panelInstallsAndRemovesTheDecorator() {
        val manager = RecordingDecoratorManager()
        val auxiliary = CvsCommittedChangesProvider(project.get()).createActions(manager, null)
        val changeset = changeset(file("m/a.txt", "1.2"))

        tags.put(root(changeset), TagIndex.build(mapOf("m/a.txt" to listOf("TEST" to "1.2"))))
        ApplicationManager.getApplication().invokeAndWait {}
        val installed = manager.decorators.toList()
        val repaints = manager.repaints
        checkNotNull(auxiliary).calledOnViewDispose.run()

        assertTrue(installed.single() is TagRowDecorator, "$installed")
        assertTrue(repaints > 0)
        assertEquals(emptyList<CommittedChangeListDecorator>(), manager.decorators)
    }

    private class RecordingDecoratorManager : DecoratorManager {
        val decorators = mutableListOf<CommittedChangeListDecorator>()
        @Volatile
        var repaints = 0

        override fun install(decorator: CommittedChangeListDecorator) {
            decorators += decorator
        }

        override fun remove(decorator: CommittedChangeListDecorator) {
            decorators -= decorator
        }

        override fun repaintTree() {
            repaints++
        }

        override fun reportLoadedLists(listener: CommittedChangeListsListener) = Unit

        override fun removeFilteringStrategy(key: CommittedChangesFilterKey) = Unit

        override fun setFilteringStrategy(filteringStrategy: ChangeListFilteringStrategy): Boolean = false
    }

    /** One file of a changeset: its repository path, revision, state and whether its revision added it. */
    private class File(val path: String, val revision: String, val state: String, val added: Boolean)

    private fun file(path: String, revision: String, state: String = "Exp", added: Boolean = false) = File(path, revision, state, added)

    private fun root(changeset: CvsChangeList): String = changeset.environment.cvsRootAsString

    /** A changeset of [files] read from the stream format of the committed-changes cache. */
    private fun changeset(vararg files: File): CvsChangeList {
        val bytes = ByteArrayOutputStream()
        DataOutputStream(bytes).use { out ->
            out.writeLong(0L)
            out.writeLong(0L)
            out.writeLong(1L)
            out.writeUTF("message")
            out.writeUTF("alice")
            out.writeUTF("m")
            out.writeInt(files.size)
            for (file in files) {
                out.writeUTF(file.path)
                out.writeUTF(file.revision)
                out.writeLong(0L)
                out.writeUTF("alice")
                out.writeUTF(file.state)
                // An added revision has no line counts.
                out.writeUTF(if (file.added) "" else "+1 -1")
                out.writeUTF("message")
                out.writeUTF("")
                out.writeUTF("")
            }
        }
        val environment = CvsApplicationLevelConfiguration.createNewConfiguration(CvsApplicationLevelConfiguration.getInstance())
            .apply { CVS_ROOT = ":pserver:alice@localhost:/repo" }
        return CvsChangeList(project.get(), environment, null, DataInputStream(bytes.toByteArray().inputStream()))
    }
}
