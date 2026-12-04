package by.devlab.vcs

import com.intellij.cvsSupport2.CvsVcs2
import com.intellij.cvsSupport2.application.CvsEntriesManager
import com.intellij.cvsSupport2.application.CvsStorageSupportingDeletionComponent
import com.intellij.testFramework.junit5.RunInEdt
import com.intellij.testFramework.junit5.TestApplication
import com.intellij.testFramework.junit5.fixture.projectFixture
import com.intellij.testFramework.junit5.fixture.tempPathFixture
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test

/**
 * Capability vcs-registration, requirement "CVS can be activated again". The project has no CVS mapping, so CVS is
 * inactive until a test activates it; "file tracking is active" is the entries manager's state.
 */
@TestApplication
@RunInEdt(writeIntent = true)
class CvsReactivationTest {

    private val project = projectFixture(tempPathFixture(), openAfterCreation = true)

    private val tracking get() = CvsEntriesManager.getInstance().isActive

    @BeforeEach
    fun cvsIsInactive() {
        assertFalse(tracking, "CVS file tracking is active before the test")
    }

    @Test
    @DisplayName("CVS is activated again after deactivation")
    fun cvsIsActivatedAgainAfterDeactivation() {
        val vcs = CvsVcs2.getInstance(project.get())
        vcs.doActivate()
        vcs.doDeactivate()
        try {
            vcs.doActivate()

            assertTrue(tracking)
        } finally {
            vcs.doDeactivate()
        }
    }

    @Test
    @DisplayName("Deactivation after re-activation stops the tracking")
    fun deactivationAfterReactivationStopsTheTracking() {
        val vcs = CvsVcs2.getInstance(project.get())
        vcs.doActivate()
        vcs.doDeactivate()
        runCatching { vcs.doActivate() }
        vcs.doDeactivate()

        assertFalse(tracking)
    }

    @Test
    @DisplayName("Repeated activation is undone by one deactivation")
    fun repeatedActivationIsUndoneByOneDeactivation() {
        val component = CvsStorageSupportingDeletionComponent.getInstance(project.get())
        component.activate()
        component.activate()
        component.deactivate()
        val active = tracking
        // Leave the application's entries manager as the test found it.
        while (CvsEntriesManager.getInstance().isActive) CvsEntriesManager.getInstance().deactivate()

        assertFalse(active)
    }
}
