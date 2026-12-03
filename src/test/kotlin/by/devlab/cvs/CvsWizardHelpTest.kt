package by.devlab.cvs

import com.intellij.cvsSupport2.ui.experts.CvsWizard
import com.intellij.cvsSupport2.ui.experts.checkout.CheckoutWizard
import com.intellij.cvsSupport2.ui.experts.importToCvs.ImportWizard
import com.intellij.ide.wizard.AbstractWizard
import com.intellij.openapi.util.Disposer
import com.intellij.testFramework.junit5.TestApplication
import com.intellij.testFramework.junit5.fixture.projectFixture
import com.intellij.testFramework.junit5.fixture.tempPathFixture
import com.intellij.testFramework.runInEdtAndWait
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import sun.misc.Unsafe

/**
 * Capability vcs-registration, requirement "CVS wizards keep their help topics": the help topic the Help button of each
 * CVS wizard opens (the wizard's `getHelpId()`, which `AbstractWizard`'s help action uses).
 *
 * The checkout and import wizards cannot be constructed headless (their location step creates a drop target, which
 * throws `HeadlessException`), so their classes are allocated without a constructor; the help topic is a constant that
 * uses no instance state (design.md decision 13).
 */
@TestApplication
class CvsWizardHelpTest {

    private val tempDir = tempPathFixture()
    private val project = projectFixture(tempDir)

    @Test
    @DisplayName("Checkout wizard help topic")
    fun checkoutWizardHelpTopic() {
        assertEquals("cvs.checkOutPrj", helpTopic(allocate(CheckoutWizard::class.java)))
    }

    @Test
    @DisplayName("Import wizard help topic")
    fun importWizardHelpTopic() {
        assertEquals("cvs.import", helpTopic(allocate(ImportWizard::class.java)))
    }

    @Test
    @DisplayName("Wizard without a help topic")
    fun wizardWithoutAHelpTopic() = runInEdtAndWait {
        val wizard = object : CvsWizard("CVS Wizard Help Test", project.get()) {}
        try {
            assertNull(helpTopic(wizard))
        }
        finally {
            Disposer.dispose(wizard.disposable)
        }
    }

    /** The protected `AbstractWizard.getHelpId()` of [wizard]. */
    private fun helpTopic(wizard: AbstractWizard<*>): String? =
        AbstractWizard::class.java.getDeclaredMethod("getHelpId").apply { isAccessible = true }.invoke(wizard) as String?

    /** An instance of [type] whose constructor has not run. */
    private fun <T> allocate(type: Class<T>): T {
        val unsafe = Unsafe::class.java.getDeclaredField("theUnsafe").apply { isAccessible = true }.get(null) as Unsafe
        return type.cast(unsafe.allocateInstance(type))
    }
}
