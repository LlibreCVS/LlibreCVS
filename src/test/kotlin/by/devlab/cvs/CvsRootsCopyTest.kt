package by.devlab.cvs

import com.intellij.cvsSupport2.config.CvsApplicationLevelConfiguration
import com.intellij.cvsSupport2.config.CvsRootConfiguration
import com.intellij.cvsSupport2.config.ui.CvsConfigurationsListEditor
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.KeyboardShortcut
import com.intellij.openapi.actionSystem.ex.ActionUtil
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.util.SystemInfo
import com.intellij.testFramework.TestActionEvent
import com.intellij.testFramework.junit5.TestApplication
import com.intellij.testFramework.junit5.fixture.projectFixture
import com.intellij.testFramework.junit5.fixture.tempPathFixture
import com.intellij.testFramework.runInEdtAndWait
import com.intellij.ui.CommonActionsPanel
import com.intellij.util.ui.UIUtil
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import java.awt.Component
import java.awt.event.InputEvent
import java.awt.event.KeyEvent
import javax.swing.JComponent
import javax.swing.JList
import javax.swing.KeyStroke

/**
 * Capability cvs-connections, requirement "CVS Roots dialog copies the selected root": the Copy action of the roots
 * list in the CVS Roots dialog, found through the Ctrl+D (Cmd+D on macOS) shortcut registered on the list.
 */
@TestApplication
class CvsRootsCopyTest {

    private val tempDir = tempPathFixture()
    private val project = projectFixture(tempDir)

    @Test
    @DisplayName("Copy needs a selected root")
    fun copyNeedsASelectedRoot() = withRootsDialog { list, copy ->
        list.clearSelection()
        val event = TestActionEvent.createTestEvent(copy)
        copy.update(event)
        assertFalse(event.presentation.isEnabled, "Copy is enabled without a selected root")
    }

    @Test
    @DisplayName("Copy adds a copy of the selected root")
    fun copyAddsACopyOfTheSelectedRoot() = withRootsDialog { list, copy ->
        list.selectedIndex = 0
        val event = TestActionEvent.createTestEvent(copy)
        copy.update(event)
        assertTrue(event.presentation.isEnabled, "Copy is disabled with a selected root")
        copy.actionPerformed(event)
        val model = list.model
        assertEquals(2, model.size)
        assertEquals(CVS_ROOT, (model.getElementAt(1) as CvsRootConfiguration).CVS_ROOT)
        assertEquals(1, list.selectedIndex)
    }

    @Test
    @DisplayName("Copy shortcut on the roots list")
    fun copyShortcutOnTheRootsList() = withRootsDialog { list, shortcutAction ->
        // withRootsDialog found the action only through Ctrl+D (Cmd+D) registered on the roots list; what that keystroke
        // triggers there must copy the selected root.
        list.selectedIndex = 0
        val event = TestActionEvent.createTestEvent(shortcutAction)
        shortcutAction.update(event)
        assertTrue(event.presentation.isEnabled, "the Ctrl+D action is disabled with a selected root")
        shortcutAction.actionPerformed(event)
        assertEquals(2, list.model.size, "the Ctrl+D action did not copy the selected root")
    }

    /** Runs [body] on the EDT with the roots list of a CVS Roots dialog holding one root and its Copy action. */
    private fun withRootsDialog(body: (JList<*>, AnAction) -> Unit) = runInEdtAndWait {
        val root = CvsApplicationLevelConfiguration.createNewConfiguration(CvsApplicationLevelConfiguration.getInstance())
        root.CVS_ROOT = CVS_ROOT
        val editor = CvsConfigurationsListEditor(mutableListOf(root), project.get())
        try {
            // The headless dialog peer has no content pane to search, so the list is read from the dialog itself.
            val list = CvsConfigurationsListEditor::class.java.getDeclaredField("myList").apply { isAccessible = true }
                .get(editor) as JList<*>
            // The toolbar registers its shortcuts on the list when it is shown; the headless dialog is never shown.
            val toolbar = generateSequence<Component>(list) { it.parent }.last()
                .let { checkNotNull(UIUtil.findComponentOfType(it as JComponent, CommonActionsPanel::class.java)) }
            toolbar.addNotify()
            val copy = ActionUtil.getActions(list).singleOrNull { action ->
                action.shortcutSet.shortcuts.any { it is KeyboardShortcut && it.firstKeyStroke == COPY_KEYSTROKE }
            }
            checkNotNull(copy) { "no action with $COPY_KEYSTROKE on the roots list: ${ActionUtil.getActions(list)}" }
            body(list, copy)
        }
        finally {
            Disposer.dispose(editor.disposable)
        }
    }

    private companion object {
        const val CVS_ROOT = ":pserver:user@localhost:2401/cvsroot"
        val COPY_KEYSTROKE: KeyStroke =
            KeyStroke.getKeyStroke(KeyEvent.VK_D, if (SystemInfo.isMac) InputEvent.META_MASK else InputEvent.CTRL_MASK)
    }
}
