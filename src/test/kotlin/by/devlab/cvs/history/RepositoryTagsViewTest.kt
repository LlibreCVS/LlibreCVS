package by.devlab.cvs.history

import by.devlab.vcs.FakeWorkingCopy
import com.intellij.cvsSupport2.changeBrowser.CvsChangeList
import com.intellij.cvsSupport2.changeBrowser.CvsCommittedChangesProvider
import com.intellij.cvsSupport2.config.CvsApplicationLevelConfiguration
import com.intellij.openapi.actionSystem.ActionGroup
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.DefaultActionGroup
import com.intellij.openapi.actionSystem.Presentation
import com.intellij.openapi.actionSystem.ex.CustomComponentAction
import com.intellij.openapi.actionSystem.impl.ActionToolbarImpl
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.vcs.FileStatus
import com.intellij.openapi.vcs.ProjectLevelVcsManager
import com.intellij.openapi.vcs.VcsDirectoryMapping
import com.intellij.openapi.vcs.changes.Change
import com.intellij.openapi.vcs.changes.ChangesUtil
import com.intellij.openapi.vcs.changes.committed.ChangeListFilteringStrategy
import com.intellij.openapi.vcs.changes.committed.CommittedChangeListDecorator
import com.intellij.openapi.vcs.changes.committed.CommittedChangeListsListener
import com.intellij.openapi.vcs.changes.committed.CommittedChangesBrowserUseCase
import com.intellij.openapi.vcs.changes.committed.CommittedChangesFilterComponent
import com.intellij.openapi.vcs.changes.committed.CommittedChangesFilterKey
import com.intellij.openapi.vcs.changes.committed.CommittedChangesTreeBrowser
import com.intellij.openapi.vcs.changes.committed.DecoratorManager
import com.intellij.openapi.vcs.changes.committed.ProjectCommittedChangesPanel
import com.intellij.openapi.vcs.changes.ui.ChangesTree
import com.intellij.openapi.vcs.changes.ui.VcsTreeModelData
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.junit5.TestApplication
import com.intellij.testFramework.junit5.fixture.projectFixture
import com.intellij.testFramework.junit5.fixture.tempPathFixture
import com.intellij.testFramework.runInEdtAndWait
import com.intellij.ui.JBColor
import com.intellij.ui.PopupHandler
import com.intellij.ui.SearchTextField
import com.intellij.util.ui.UIUtil
import com.intellij.util.ui.tree.TreeUtil
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotSame
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import java.awt.BorderLayout
import java.awt.Component
import java.awt.Rectangle
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.util.function.Function
import javax.swing.JComponent
import javax.swing.JLabel
import javax.swing.JTree
import javax.swing.tree.DefaultMutableTreeNode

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

    @Test
    @DisplayName("File field finds changesets by file name or path")
    fun fileFieldFindsChangesetsByFileNameOrPath() = onPanel { view ->
        view.load(
            changeset(file("m/billing/InvoiceForm/App.jsp", "1.2"), message = "billing"),
            changeset(file("m/Other.txt", "1.3"), message = "other"),
        )
        // Mapped after the panel opened, so that the panel reads no tags from a server that does not exist.
        mapModuleTo("web")

        for (text in listOf("app.jsp", "billing/InvoiceForm", " billing\\invoiceform ", "m/billing", "/web/billing/")) {
            view.typeFile("")
            view.awaitShown("billing", "other")
            view.typeFile(text)
            view.awaitShown("billing")
        }
        view.typeFile("web/other")
        view.awaitShown("other")
        view.typeFile("nowhere.txt")
        view.awaitShown()

        // A toolbar too narrow for the field shows it once more in its overflow popup: another field with the same text.
        val inPopup = view.createFileField()
        assertNotSame(view.fileField, inPopup)
        assertEquals("nowhere.txt", inPopup.text)
        inPopup.textEditor.text = "app.jsp"
        assertEquals("app.jsp", view.fileField.text)
        view.awaitShown("billing")
    }

    @Test
    @DisplayName("File field works together with the IDE's search")
    fun fileFieldWorksTogetherWithTheIdeSearch() = onPanel { view ->
        view.load(
            changeset(file("m/a.txt", "1.2"), message = "login fix"),
            changeset(file("m/a.txt", "1.3"), message = "report"),
            changeset(file("m/b.txt", "1.2"), message = "login page"),
        )

        view.typeIdeSearch("login")
        view.awaitShown("login fix", "login page")
        view.typeFile("a.txt")
        view.awaitShown("login fix")
        view.typeIdeSearch("")
        view.awaitShown("login fix", "report")
        view.typeIdeSearch("login")
        view.awaitShown("login fix")
        view.typeFile("")
        view.awaitShown("login fix", "login page")
    }

    @Test
    @DisplayName("Clearing the File field restores the list")
    fun clearingTheFileFieldRestoresTheList() = onPanel { view ->
        view.load(changeset(file("m/a.txt", "1.2"), message = "a"), changeset(file("m/b.txt", "1.2"), message = "b"))

        for (empty in listOf("", "  ")) {
            view.typeFile("a.txt")
            // Enter applies the text without the delay.
            view.fileField.textEditor.postActionEvent()
            assertEquals(listOf("a"), view.shown())
            view.typeFile(empty)
            view.awaitShown("a", "b")
        }
    }

    @Test
    @DisplayName("Newly loaded changesets are filtered")
    fun newlyLoadedChangesetsAreFiltered() = onPanel { view ->
        view.load(changeset(file("m/a.txt", "1.2"), message = "a2"), changeset(file("m/b.txt", "1.2"), message = "b2"))
        view.typeFile("a.txt")
        view.awaitShown("a2")

        view.load(changeset(file("m/a.txt", "1.3"), message = "a3"), changeset(file("m/b.txt", "1.3"), message = "b3"))
        assertEquals(listOf("a3"), view.shown())

        view.browser.append(
            listOf(changeset(file("m/a.txt", "1.4"), message = "a4"), changeset(file("m/b.txt", "1.4"), message = "b4"))
        )
        assertEquals(listOf("a3", "a4"), view.shown())
    }

    @Test
    @DisplayName("Found changeset shows all its files")
    fun foundChangesetShowsAllItsFiles() = onPanel { view ->
        view.load(
            changeset(file("m/a.txt", "1.2"), file("m/b.txt", "1.2"), message = "both"),
            changeset(file("m/c.txt", "1.2"), message = "c"),
        )
        view.typeFile("a.txt")
        view.awaitShown("both")

        TreeUtil.selectNode(view.tree, view.nodes().single())

        PlatformTestUtil.waitWithEventsDispatching(
            { "changed files: ${view.changedFiles()}" }, { view.changedFiles() == listOf("a.txt", "b.txt") }, 10,
        )
    }

    @Test
    @DisplayName("File field is three times as wide")
    fun fileFieldIsThreeTimesAsWide() = onPanel { view ->
        for (scale in listOf(1, 2)) {
            view.showToolbar(scale) { row ->
                row.resize(row.leastWidth + 3 * row.tenColumns)
                assertEquals(3 * row.tenColumns, row.field.width, "font scale $scale")
            }
            // The overflow popup creates a field of its own and gives it the width it asks for.
            val inPopup = view.createFileField()
            inPopup.textEditor.font = inPopup.textEditor.font.let { it.deriveFont(it.size2D * scale) }
            inPopup.parent.apply { size = preferredSize }.doLayout()
            assertEquals(3 * tenColumns(scale), inPopup.width, "in the popup, font scale $scale")
        }
    }

    @Test
    @DisplayName("File field shrinks and grows with the view")
    fun fileFieldShrinksAndGrowsWithTheView() = onPanel { view ->
        for (scale in listOf(1, 2)) {
            view.showToolbar(scale) { row ->
                val full = 2 * row.tenColumns
                val narrower = listOf(full + 200, full + 10, full - 10, row.tenColumns, 10, 1, 0)
                for (extra in narrower + narrower.reversed()) {
                    row.resize(row.leastWidth + extra)

                    val step = "font scale $scale, row ${row.width}, least ${row.leastWidth}"
                    assertEquals(row.toolbar.components.toList(), row.visible(), step)
                    assertEquals(minOf(row.width - row.leastWidth, full) + row.tenColumns, row.field.width, step)
                    assertEquals(row.buttonsAtFirst, row.buttons(), step)
                    assertEquals(row.ideSearch.preferredSize.width, row.ideSearch.width, step)
                }
            }
        }
    }

    @Test
    @DisplayName("Narrow toolbar keeps the other controls")
    fun narrowToolbarKeepsTheOtherControls() = onPanel { view ->
        view.showToolbar(1) { row ->
            for (missing in listOf(1, 60)) {
                row.resize(row.leastWidth - missing)

                assertEquals(row.toolbar.components.toList() - row.file, row.visible(), "row ${row.width}, least ${row.leastWidth}")
                assertEquals(row.buttonsAtFirst, row.buttons())
                assertEquals(row.ideSearch.preferredSize.width, row.ideSearch.width)
            }
            row.resize(row.leastWidth)
            assertTrue(row.file in row.visible(), "the field comes back when its least width fits")
        }
    }

    /** The laid-out row of the toolbar and the IDE's search field, with the font of the File field [scale] times as large. */
    private class ToolbarRow(private val panel: JComponent, val toolbar: ActionToolbarImpl, val ideSearch: JComponent, scale: Int) {
        val file = toolbar.components.single { UIUtil.findComponentOfType(it as JComponent, SearchTextField::class.java) != null } as JComponent
        val field = checkNotNull(UIUtil.findComponentOfType(file, SearchTextField::class.java))
        val tenColumns = tenColumns(scale)

        init {
            field.textEditor.font = field.textEditor.font.let { it.deriveFont(it.size2D * scale) }
        }

        /** The width of the row in which everything fits with a ten-column File field. */
        val leastWidth: Int = run {
            val label = checkNotNull(UIUtil.findComponentOfType(file, JLabel::class.java))
            val gap = (file.layout as BorderLayout).hgap + file.insets.left + file.insets.right
            (toolbar.components.toList() - file).sumOf { it.preferredSize.width } + toolbar.insets.left + toolbar.insets.right +
                label.preferredSize.width + gap + tenColumns + ideSearch.preferredSize.width
        }

        val width: Int get() = toolbar.parent.width

        val buttonsAtFirst = run { resize(leastWidth + 1000); buttons() }

        fun visible(): List<Component> =
            toolbar.components.filter { Rectangle(0, 0, toolbar.width, toolbar.height).contains(it.bounds) }

        /** The places and sizes of everything on the toolbar but the File field. */
        fun buttons(): List<Rectangle> = (toolbar.components.toList() - file).map { it.bounds }

        /** Resizes the view until the row gets [width]. */
        fun resize(width: Int) {
            // The row gets a share of the view: it is above the list, beside the changed files. A pixel more for the view
            // is at most one more for the row.
            var missing = width - this.width
            while (missing != 0) {
                panel.setSize(panel.width + missing, 400)
                panel.validate()
                missing = width - this.width
            }
        }
    }

    /** A real Repository panel of the CVS provider and its two search fields. */
    private class RepositoryView(private val panel: JComponent) {
        val browser = checkNotNull(UIUtil.findComponentOfType(panel, CommittedChangesTreeBrowser::class.java))
        val tree: JTree = UIUtil.findComponentsOfType(panel, JTree::class.java).single { it.javaClass.simpleName == "ChangesBrowserTree" }
        private val changes = checkNotNull(UIUtil.findComponentOfType(panel, ChangesTree::class.java))
        private val ideSearch = checkNotNull(UIUtil.findComponentOfType(panel, CommittedChangesFilterComponent::class.java))

        /** The search field of the toolbar action labelled File; a headless toolbar does not lay its components out. */
        fun createFileField(): SearchTextField = UIUtil.findComponentsOfType(panel, ActionToolbarImpl::class.java)
            .single { it.place == "CommittedChangesTree" }
            .let { toolbar -> (toolbar.actionGroup as DefaultActionGroup).getChildActionsOrStubs().toList() }
            .filterIsInstance<CustomComponentAction>()
            .map { it.createCustomComponent(Presentation(), "CommittedChangesTree") }
            .firstOrNull { component -> UIUtil.findComponentsOfType(component, JLabel::class.java).any { it.text == "File:" } }
            ?.let { UIUtil.findComponentOfType(it, SearchTextField::class.java) }
            ?: error("no File field on the Repository toolbar")

        val fileField = createFileField()

        /** Runs [test] on the laid-out toolbar row. */
        fun showToolbar(fontScale: Int, test: (ToolbarRow) -> Unit) {
            val toolbar = UIUtil.findComponentsOfType(panel, ActionToolbarImpl::class.java).single { it.place == "CommittedChangesTree" }
            panel.addNotify()
            try {
                PlatformTestUtil.waitForFuture(toolbar.updateActionsAsync())
                test(ToolbarRow(panel, toolbar, ideSearch, fontScale))
            } finally {
                panel.removeNotify()
            }
        }

        fun load(vararg lists: CvsChangeList) = browser.setItems(lists.toList(), CommittedChangesBrowserUseCase.COMMITTED)

        fun typeFile(text: String) {
            fileField.textEditor.text = text
        }

        fun typeIdeSearch(text: String) {
            ideSearch.setFilter(text)
            ideSearch.filter()
        }

        fun nodes(): List<DefaultMutableTreeNode> =
            TreeUtil.treeNodeTraverser(tree.model.root as DefaultMutableTreeNode).filterIsInstance<DefaultMutableTreeNode>()
                .filter { it.userObject is CvsChangeList }

        /** The comments of the changesets in the list, sorted. */
        fun shown(): List<String> = nodes().map { (it.userObject as CvsChangeList).comment }.sorted()

        fun awaitShown(vararg comments: String) =
            PlatformTestUtil.waitWithEventsDispatching({ "shown: ${shown()}, not ${comments.toList()}" }, { shown() == comments.toList() }, 10)

        fun changedFiles(): List<String> =
            VcsTreeModelData.all(changes).userObjects(Change::class.java).map { ChangesUtil.getFilePath(it).name }.sorted()
    }

    private fun onPanel(test: (RepositoryView) -> Unit) = runInEdtAndWait {
        val panel = ProjectCommittedChangesPanel(project.get(), CvsCommittedChangesProvider(project.get()))
        try {
            test(RepositoryView(panel))
        } finally {
            Disposer.dispose(panel)
        }
    }

    /** Checks the module `m` of the changesets' repository out as [folder] of the project (administrative files only). */
    private fun mapModuleTo(folder: String) {
        val copy = FakeWorkingCopy.write(Files.createDirectories(Path.of(project.get().basePath!!, folder)), CVSROOT, "m")
        val directory = checkNotNull(LocalFileSystem.getInstance().refreshAndFindFileByNioFile(copy))
        ProjectLevelVcsManager.getInstance(project.get()).setDirectoryMappings(listOf(VcsDirectoryMapping(directory.path, "CVS")))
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
    private fun changeset(vararg files: File, message: String = "message"): CvsChangeList {
        val bytes = ByteArrayOutputStream()
        DataOutputStream(bytes).use { out ->
            out.writeLong(0L)
            out.writeLong(0L)
            out.writeLong(1L)
            out.writeUTF(message)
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
            .apply { CVS_ROOT = CVSROOT }
        return CvsChangeList(project.get(), environment, null, DataInputStream(bytes.toByteArray().inputStream()))
    }

    private companion object {
        const val CVSROOT = ":pserver:alice@localhost:/repo"

        /** The width of an IDE search field of ten columns with a font [scale] times as large as the default. */
        fun tenColumns(scale: Int): Int = SearchTextField(false).run {
            textEditor.columns = 10
            textEditor.font = textEditor.font.let { it.deriveFont(it.size2D * scale) }
            preferredSize.width
        }
    }
}
