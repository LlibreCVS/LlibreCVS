package by.devlab.cvs

import com.intellij.cvsSupport2.actions.cvsContext.CvsContext
import com.intellij.cvsSupport2.actions.cvsContext.CvsContextWrapper
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.actionSystem.DataContext
import com.intellij.openapi.actionSystem.DataKey
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.editor.EditorFactory
import com.intellij.openapi.vcs.FilePath
import com.intellij.openapi.vcs.VcsDataKeys
import com.intellij.openapi.vcs.changes.Change
import com.intellij.openapi.vcs.changes.ChangeList
import com.intellij.openapi.vcs.changes.CurrentContentRevision
import com.intellij.openapi.vcs.actions.VcsContextFactory
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.testFramework.TestActionEvent
import com.intellij.testFramework.junit5.TestApplication
import com.intellij.testFramework.junit5.fixture.projectFixture
import com.intellij.testFramework.junit5.fixture.tempPathFixture
import com.intellij.testFramework.runInEdtAndWait
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import java.io.File
import java.nio.file.Files

/**
 * Capability cvs-operations, requirement "CVS actions act on the files selected in the IDE": what the CVS context of an
 * action returns for the data of the action event, for both factories (the context of `update` and the cached one of
 * a performed action).
 */
@TestApplication
class CvsContextTest {

    private val tempDir = tempPathFixture()
    private val project = projectFixture(tempDir)

    private val action = object : AnAction("CVS Context Test") {
        override fun actionPerformed(e: AnActionEvent) = Unit
    }

    private val factories = mapOf<String, (AnActionEvent) -> CvsContext>(
        "createInstance" to CvsContextWrapper::createInstance,
        "createCachedInstance" to CvsContextWrapper::createCachedInstance,
    )

    @Test
    @DisplayName("Selection is read from the action data")
    fun selectionIsReadFromTheActionData() = withEditors(1) { (editor) ->
        val files = files("a.txt", "b.txt")
        val paths = files.map(::filePath)
        val change = Change(null, CurrentContentRevision(paths[0]))
        val list = changeList("Changes", change)
        val data = mutableMapOf<DataKey<*>, Any>(
            CommonDataKeys.PROJECT to project.get(),
            VcsDataKeys.VIRTUAL_FILES to files,
            VcsDataKeys.FILE_PATHS to paths,
            CommonDataKeys.EDITOR to editor,
            VcsDataKeys.CHANGES to arrayOf(change),
            VcsDataKeys.CHANGE_LISTS to arrayOf<ChangeList>(list),
        )
        for ((factory, create) in factories) {
            val event = TestActionEvent.createTestEvent(action, dataContext(data))
            val context = create(event)
            assertSame(project.get(), context.project, factory)
            assertEquals(files[0], context.selectedFile, factory)
            assertArrayEquals(files.toTypedArray(), context.selectedFiles, factory)
            assertEquals(files, context.selectedFilesCollection.toList(), factory)
            assertEquals(paths[0], context.selectedFilePath, factory)
            assertArrayEquals(paths.toTypedArray(), context.selectedFilePaths, factory)
            assertEquals(ioFiles(files)[0], context.selectedIOFile, factory)
            assertArrayEquals(ioFiles(files), context.selectedIOFiles, factory)
            assertSame(editor, context.editor, factory)
            assertArrayEquals(arrayOf(change), context.selectedChanges, factory)
            assertArrayEquals(arrayOf<ChangeList>(list), context.selectedChangeLists, factory)
            assertEquals(event.place, context.place, factory)
            assertEquals("CVS Context Test", context.actionName, factory)
            assertEquals(event.modifiers, context.modifiers, factory)
        }
    }

    @Test
    @DisplayName("Selection given only as file paths")
    fun selectionGivenOnlyAsFilePaths() {
        val files = files("c.txt", "d.txt")
        val paths = files.map(::filePath)
        // FILE_PATHS, as a list of paths gives it, and FILE_PATH alone, as a single path (e.g. from a diff) gives it.
        val selections = listOf(
            "FILE_PATHS" to mapOf<DataKey<*>, Any>(CommonDataKeys.PROJECT to project.get(), VcsDataKeys.FILE_PATHS to paths),
            "FILE_PATH" to mapOf<DataKey<*>, Any>(CommonDataKeys.PROJECT to project.get(), VcsDataKeys.FILE_PATH to paths[0]),
        )
        for ((key, data) in selections) {
            val expected = if (key == "FILE_PATH") paths.take(1) else paths
            for ((factory, create) in factories) {
                val context = create(TestActionEvent.createTestEvent(action, dataContext(data)))
                val label = "$factory, $key"
                assertEquals(paths[0], context.selectedFilePath, label)
                assertArrayEquals(expected.toTypedArray(), context.selectedFilePaths, label)
                assertEquals(paths[0].ioFile, context.selectedIOFile, label)
                assertArrayEquals(expected.map { it.ioFile }.toTypedArray(), context.selectedIOFiles, label)
            }
        }
    }

    @Test
    @DisplayName("Selection is kept for the whole action")
    fun selectionIsKeptForTheWholeAction() = withEditors(2) { (editor, otherEditor) ->
        val files = files("e.txt", "f.txt")
        val paths = files.map(::filePath)
        val change = Change(null, CurrentContentRevision(paths[0]))
        val list = changeList("Changes", change)
        val data = mutableMapOf<DataKey<*>, Any>(
            CommonDataKeys.PROJECT to project.get(),
            VcsDataKeys.VIRTUAL_FILES to files,
            VcsDataKeys.FILE_PATHS to paths,
            CommonDataKeys.EDITOR to editor,
            VcsDataKeys.CHANGES to arrayOf(change),
            VcsDataKeys.CHANGE_LISTS to arrayOf<ChangeList>(list),
        )
        val context = CvsContextWrapper.createCachedInstance(TestActionEvent.createTestEvent(action, dataContext(data)))

        val other = files("g.txt")
        val otherChange = Change(null, CurrentContentRevision(filePath(other[0])))
        data[VcsDataKeys.VIRTUAL_FILES] = other
        data[VcsDataKeys.FILE_PATHS] = other.map(::filePath)
        data[CommonDataKeys.EDITOR] = otherEditor
        data[VcsDataKeys.CHANGES] = arrayOf(otherChange)
        data[VcsDataKeys.CHANGE_LISTS] = arrayOf<ChangeList>(changeList("Other", otherChange))
        data.remove(CommonDataKeys.PROJECT)

        assertSame(project.get(), context.project)
        assertEquals(files[0], context.selectedFile)
        assertArrayEquals(files.toTypedArray(), context.selectedFiles)
        assertEquals(files, context.selectedFilesCollection.toList())
        assertEquals(paths[0], context.selectedFilePath)
        assertArrayEquals(paths.toTypedArray(), context.selectedFilePaths)
        assertEquals(ioFiles(files)[0], context.selectedIOFile)
        assertArrayEquals(ioFiles(files), context.selectedIOFiles)
        assertSame(editor, context.editor)
        assertArrayEquals(arrayOf(change), context.selectedChanges)
        assertArrayEquals(arrayOf<ChangeList>(list), context.selectedChangeLists)
    }

    @Test
    @DisplayName("Empty selection")
    fun emptySelection() {
        for ((factory, create) in factories) {
            val context = create(TestActionEvent.createTestEvent(action, dataContext(emptyMap())))
            assertNull(context.project, factory)
            assertEquals(0, context.selectedFiles.size, factory)
            assertEquals(0, context.selectedFilePaths.size, factory)
            assertNull(context.selectedFile, factory)
            assertNull(context.selectedFilePath, factory)
            assertEquals(false, context.cvsIsActive(), factory)
        }
    }

    /** A data context that reads [data] on every call, so a test can change the selection after the event exists. */
    private fun dataContext(data: Map<DataKey<*>, Any>) = DataContext { id -> data.entries.firstOrNull { it.key.name == id }?.value }

    private fun files(vararg names: String): List<VirtualFile> = names.map { name ->
        val file = Files.writeString(tempDir.get().resolve(name), "$name\n")
        checkNotNull(LocalFileSystem.getInstance().refreshAndFindFileByNioFile(file)) { "$file not found" }
    }

    private fun filePath(file: VirtualFile): FilePath = VcsContextFactory.getInstance().createFilePathOn(file)

    private fun ioFiles(files: List<VirtualFile>): Array<File> = files.map { filePath(it).ioFile }.toTypedArray()

    private fun changeList(name: String, vararg changes: Change) = object : ChangeList {
        override fun getChanges(): Collection<Change> = changes.toList()
        override fun getName(): String = name
        override fun getComment(): String? = null
    }

    /** Runs [block] with [count] editors, released afterwards. */
    private fun withEditors(count: Int, block: (List<Editor>) -> Unit) {
        val factory = EditorFactory.getInstance()
        val editors = mutableListOf<Editor>()
        try {
            runInEdtAndWait { repeat(count) { editors += factory.createEditor(factory.createDocument("text")) } }
            block(editors)
        } finally {
            runInEdtAndWait { editors.forEach(factory::releaseEditor) }
        }
    }
}
