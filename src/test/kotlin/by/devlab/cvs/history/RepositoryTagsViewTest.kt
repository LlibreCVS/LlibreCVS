package by.devlab.cvs.history

import com.intellij.cvsSupport2.changeBrowser.CvsChangeList
import com.intellij.cvsSupport2.changeBrowser.CvsCommittedChangesProvider
import com.intellij.cvsSupport2.config.CvsApplicationLevelConfiguration
import com.intellij.openapi.actionSystem.ActionGroup
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.DefaultActionGroup
import com.intellij.openapi.actionSystem.impl.ActionToolbarImpl
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.vcs.FileStatus
import com.intellij.openapi.vcs.changes.committed.ChangeListFilteringStrategy
import com.intellij.openapi.vcs.changes.committed.CommittedChangeListDecorator
import com.intellij.openapi.vcs.changes.committed.CommittedChangeListsListener
import com.intellij.openapi.vcs.changes.committed.CommittedChangesFilterKey
import com.intellij.openapi.vcs.changes.committed.DecoratorManager
import com.intellij.openapi.vcs.changes.committed.ProjectCommittedChangesPanel
import com.intellij.ui.PopupHandler
import com.intellij.util.ui.UIUtil
import com.intellij.testFramework.runInEdtAndWait
import java.util.function.Function
import javax.swing.JComponent
import com.intellij.ui.JBColor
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

    // The Repository panel installs the row decorator, repaints on new tags and removes it on dispose; the decorator
    // paints the row text, and nothing for an empty one.
    @Test
    @DisplayName("Row text painted on the commit row")
    fun rowTextPaintedOnTheCommitRow() {
        val manager = RecordingDecoratorManager()
        val auxiliary = CvsCommittedChangesProvider(project.get()).createActions(manager, null)
        val tagged = changeset(file("m/a.txt", "1.2"))
        val other = changeset(file("m/gone.txt", "1.2", "dead"))

        tags.put(root(tagged), TagIndex.build(mapOf("m/a.txt" to listOf("TEST" to "1.2"))))
        ApplicationManager.getApplication().invokeAndWait {}
        val installed = manager.decorators.toList()
        val repaints = manager.repaints

        assertTrue(installed.single() is TagRowDecorator, "$installed")
        assertTrue(repaints > 0, "the view is repainted when new tags arrive")
        val decorator = installed.single()
        assertEquals("TEST", (decorator.decorate(tagged) as TagRowDecorator.TextIcon).text)
        assertTrue(decorator.decorate(tagged)!!.iconWidth > 0)
        assertNull(decorator.decorate(other), "nothing for an empty row text")

        checkNotNull(auxiliary).calledOnViewDispose.run()

        assertEquals(emptyList<CommittedChangeListDecorator>(), manager.decorators)
    }

    @Test
    @DisplayName("Tagged file shows its tags")
    fun taggedFileShowsItsTags() {
        val changeset = changeset(file("m/a.txt", "1.2"))
        tags.put(root(changeset), TagIndex.build(mapOf("m/a.txt" to listOf("TEST" to "1.2", "D482026" to "1.2"))))

        val change = changeset.changes.single()

        assertEquals("D482026, TEST", change.getOriginText(project.get()))
        assertEquals(FileStatus.MODIFIED, change.fileStatus)
    }

    @Test
    @DisplayName("Untagged file is red")
    fun untaggedFileIsRed() {
        val changeset = changeset(file("m/b.txt", "1.3"))
        tags.put(root(changeset), TagIndex.build(mapOf("m/a.txt" to listOf("TEST" to "1.2"))))

        val change = changeset.changes.single()

        assertEquals(TaggedChange.UNTAGGED, change.fileStatus)
        assertEquals(JBColor.RED, change.fileStatus.color)
        assertNull(change.getOriginText(project.get()))
    }

    @Test
    @DisplayName("Removed file is not red")
    fun removedFileIsNotRed() {
        val changeset = changeset(file("m/gone.txt", "1.2", "dead"))
        tags.put(root(changeset), TagIndex.build(mapOf("m/a.txt" to listOf("TEST" to "1.2"))))

        assertEquals(FileStatus.DELETED, changeset.changes.single().fileStatus)
    }

    @Test
    @DisplayName("Nothing shown before the tags are loaded")
    fun nothingShownBeforeTheTagsAreLoaded() {
        val changeset = changeset(file("m/b.txt", "1.3"), file("m/c.txt", "1.1", added = true))

        assertEquals(listOf(FileStatus.MODIFIED, FileStatus.ADDED), changeset.changes.map { it.fileStatus })
        assertEquals(listOf(null, null), changeset.changes.map { it.getOriginText(project.get()) })
        assertEquals("", tags.rowText(changeset))
    }

    // The platform builds the Repository tab's changeset context menu from the CommittedChangesToolbar group, the popup
    // actions the VCS provider returns for the panel and Copy Revision Number; the test takes the group of the popup
    // handler the platform installed on the panel's changes tree, not a group named in plugin.xml.
    @Test
    @DisplayName("Copy File List in the context menu only")
    fun copyFileListInTheContextMenuOnly() {
        runInEdtAndWait {
            val panel = ProjectCommittedChangesPanel(project.get(), CvsCommittedChangesProvider(project.get()))
            try {
                val popup = actionIds(treePopupGroup(panel))
                val expected = listOf(
                    "LibreCVS.PutOnTag", "LibreCVS.UpdateToChangeset", "LibreCVS.MergeChangeset",
                    "LibreCVS.UndoChangeset", "LibreCVS.CopyFileList",
                )
                val start = popup.indexOf(expected.first())
                assertTrue(start >= 0, "no Put on Tag in the context menu: $popup")
                assertEquals(expected, popup.subList(start, minOf(popup.size, start + expected.size)), "$popup")

                val toolbars = UIUtil.findComponentsOfType(panel, ActionToolbarImpl::class.java)
                    .filter { it.place == "CommittedChangesTree" }
                assertEquals(1, toolbars.size, "the Repository toolbar")
                val toolbar = actionIds(toolbars.single().actionGroup)
                assertTrue("LibreCVS.UndoChangeset" in toolbar, "$toolbar")
                assertTrue("LibreCVS.CopyFileList" !in toolbar, "$toolbar")
            } finally {
                Disposer.dispose(panel)
            }
        }
    }

    /** The action group of the context menu the platform installed on the changeset tree of [panel]. */
    private fun treePopupGroup(panel: JComponent): ActionGroup {
        for (tree in UIUtil.findComponentsOfType(panel, JComponent::class.java)) {
            for (handler in tree.mouseListeners.filterIsInstance<PopupHandler>()) {
                val values = generateSequence<Class<*>>(handler.javaClass) { it.superclass }
                    .flatMap { it.declaredFields.asSequence() }
                    .onEach { it.isAccessible = true }
                    .map { it.get(handler) }
                    .toList()
                if ("CommittedChangesTreePopup" !in values) continue
                values.filterIsInstance<ActionGroup>().firstOrNull()?.let { return it }
                @Suppress("UNCHECKED_CAST")
                values.filterIsInstance<Function<*, *>>().firstOrNull()
                    ?.let { return (it as Function<ActionManager, ActionGroup>).apply(ActionManager.getInstance()) }
            }
        }
        error("no CommittedChangesTreePopup context menu installed on the Repository panel")
    }

    /** The ids of the actions of [group], with its non-popup subgroups flattened as a menu shows them. */
    private fun actionIds(group: ActionGroup): List<String> {
        val manager = ActionManager.getInstance()
        val children: List<AnAction> =
            if (group is DefaultActionGroup) group.getChildActionsOrStubs().toList() else group.getChildren(null).toList()
        return children.flatMap { child ->
            val id = manager.getId(child)
            when {
                child is ActionGroup && !child.templatePresentation.isPopupGroup -> listOfNotNull(id) + actionIds(child)
                else -> listOfNotNull(id)
            }
        }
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
