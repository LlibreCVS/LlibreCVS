package by.devlab.cvs.checkout

import com.intellij.cvsSupport2.checkout.CvsCheckoutProvider
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.project.Project
import com.intellij.openapi.project.ProjectManager
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.vcs.CheckoutProvider
import com.intellij.openapi.vcs.VcsKey
import com.intellij.openapi.vcs.ui.VcsCloneComponent
import com.intellij.openapi.vcs.ui.VcsCloneComponentStub
import com.intellij.openapi.vcs.ui.cloneDialog.VcsCloneDialogComponentStateListener
import com.intellij.testFramework.junit5.TestApplication
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import java.awt.Component
import java.awt.Container
import java.io.File
import javax.swing.JLabel

/**
 * Capability cvs-operations, requirement "Get from Version Control offers the CVS checkout as the plugin's own page":
 * the page the real [CvsCheckoutProvider] builds for the default project (what the welcome screen passes), with the
 * wizard-and-checkout start replaced by a recorder so that no modal wizard opens.
 */
@TestApplication
class CvsCloneComponentTest {

    /** One start of the CVS checkout: the project and the listener it was given. */
    private data class Start(val project: Project, val listener: CheckoutProvider.Listener)

    private val starts = mutableListOf<Start>()

    private val provider = object : CvsCheckoutProvider() {
        override fun checkout(project: Project, listener: CheckoutProvider.Listener) {
            starts += Start(project, listener)
        }
    }

    private val project: Project = ProjectManager.getInstance().defaultProject

    private fun buildPage(): VcsCloneComponent =
        provider.buildVcsCloneComponent(project, ModalityState.nonModal(), object : VcsCloneDialogComponentStateListener {
            override fun onOkActionNameChanged(name: String) {}
            override fun onOkActionEnabled(enabled: Boolean) {}
            override fun onListItemChanged() {}
        })

    @Test
    @DisplayName("CVS shows its own page with Clone enabled")
    fun cvsShowsItsOwnPageWithCloneEnabled() {
        val page = buildPage()
        try {
            assertFalse(page is VcsCloneComponentStub, "the IDE's placeholder page was built")
            val texts = labels(page.getView()).map { it.text }
            assertTrue(texts.any { "CVS checkout wizard" in it }, "no text naming the CVS checkout wizard: $texts")
            assertTrue(page.isOkEnabled())
            assertEquals("Clone", page.getOkButtonText())
            assertTrue(page.doValidateAll().isEmpty())
            assertTrue(starts.isEmpty(), "building the page started a checkout: $starts")
        }
        finally {
            Disposer.dispose(page)
        }
    }

    @Test
    @DisplayName("Clone starts the CVS checkout with the IDE's listener")
    fun cloneStartsTheCvsCheckoutWithTheIdesListener() {
        val listener = object : CheckoutProvider.Listener {
            override fun directoryCheckedOut(directory: File, vcs: VcsKey) {}
            override fun checkoutCompleted() {}
        }
        val page = buildPage()
        try {
            page.doClone(listener)
            assertEquals(1, starts.size, "checkout starts: $starts")
            assertSame(project, starts.single().project)
            assertSame(listener, starts.single().listener)
        }
        finally {
            Disposer.dispose(page)
        }
    }

    private fun labels(component: Component): List<JLabel> = when (component) {
        is JLabel -> listOf(component)
        is Container -> component.components.flatMap(::labels)
        else -> emptyList()
    }
}
