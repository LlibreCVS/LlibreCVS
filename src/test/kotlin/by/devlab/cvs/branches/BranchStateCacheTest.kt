package by.devlab.cvs.branches

import by.devlab.cvs.branches.BranchFixtures.mapToCvs
import by.devlab.cvs.branches.BranchFixtures.refreshed
import by.devlab.cvs.branches.BranchFixtures.virtualFile
import by.devlab.cvs.branches.BranchFixtures.workingCopy
import by.devlab.vcs.FakeWorkingCopy
import com.intellij.cvsSupport2.cvsExecution.CvsOperationActivity
import com.intellij.openapi.vcs.ProjectLevelVcsManager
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
import java.nio.file.Files
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Capability cvs-branch-indicator, requirement "Mixed counts are reused": the branch operations plan from the
 * service's mixed count, and the service counts again only what changed, never during a CVS command.
 */
@TestApplication
class BranchStateCacheTest {

    private val temp = tempPathFixture()
    private val project = projectFixture(temp, openAfterCreation = true)

    /** The directories walked for a mixed count since the call: by the service's scans and by direct counts. */
    private fun walks(service: BranchStateService): () -> Int {
        val scanned = AtomicInteger()
        service.onScanDirectory = { scanned.incrementAndGet() }
        val direct = service.directCounts.get()
        return { scanned.get() + service.directCounts.get() - direct }
    }

    @Test
    @DisplayName("Operation plans from the current count")
    fun operationPlansFromTheCurrentCount() {
        val root = workingCopy(temp.get(), "wc")
        FakeWorkingCopy.fileEntry(root, "a.txt", "TBR_RELEASE")
        mapToCvs(project.get(), root)
        val service = refreshed(project.get())
        val walked = walks(service)
        try {
            val step = BranchSwitcher(project.get()).plan(SwitchTarget.Trunk, listOf(service.roots().single().path)).single()

            assertNull(step.skip, "a mixed root on the trunk is put back on the trunk")
            assertEquals(0, walked())
        } finally {
            service.onScanDirectory = {}
        }
    }

    @Test
    @DisplayName("Operation waits for a pending count")
    fun operationWaitsForAPendingCount() {
        val root = workingCopy(temp.get(), "wc")
        FakeWorkingCopy.fileEntry(root, "a.txt")
        mapToCvs(project.get(), root)
        val service = refreshed(project.get())
        val path = service.roots().single().path
        assertEquals(0, service.mixedFiles(path, 10_000))

        // The root goes to a branch while its file stays on the trunk; the new state's scan is held.
        val gate = CountDownLatch(1)
        val scanStarted = CountDownLatch(1)
        service.onScanDirectory = {
            scanStarted.countDown()
            gate.await(30, TimeUnit.SECONDS)
        }
        try {
            Files.writeString(root.resolve("CVS/Tag"), "TBR_RELEASE\n")
            virtualFile(root).refresh(false, true)
            assertTrue(scanStarted.await(30, TimeUnit.SECONDS), "the mixed scan did not start")
            val direct = service.directCounts.get()

            val count = CompletableFuture.supplyAsync { service.mixedFiles(path, 30_000) }
            Thread.sleep(500)
            assertFalse(count.isDone, "the count of 0 shown before the scan finished was used")
            gate.countDown()

            assertEquals(1, count.get(30, TimeUnit.SECONDS))
            assertEquals(direct, service.directCounts.get(), "the root was walked again")
        } finally {
            service.onScanDirectory = {}
            gate.countDown()
        }
        service.awaitRefresh()
    }

    @Test
    @DisplayName("Mapping change counts nothing again")
    fun mappingChangeCountsNothingAgain() {
        val modules = temp.get().resolve("modules")
        val a = workingCopy(modules, "module-a")
        FakeWorkingCopy.fileEntry(a, "a.txt", "TBR_RELEASE")
        val b = workingCopy(modules, "module-b", "TBR_RELEASE")
        mapToCvs(project.get(), a, b)
        val service = refreshed(project.get())
        val discoveries = service.discoveries.get()
        val walked = walks(service)
        try {
            runInEdtAndWait {
                project.get().messageBus.syncPublisher(ProjectLevelVcsManager.VCS_CONFIGURATION_CHANGED).directoryMappingChanged()
            }
            service.awaitRefresh()

            assertEquals(discoveries + 1, service.discoveries.get())
            assertEquals(0, walked())
            assertEquals("trunk * +1", checkNotNull(service.indicator(null)).text)
        } finally {
            service.onScanDirectory = {}
        }
    }

    @Test
    @DisplayName("No count during a CVS command")
    fun noCountDuringACvsCommand() {
        val root = workingCopy(temp.get(), "wc")
        FakeWorkingCopy.fileEntry(root, "a.txt")
        mapToCvs(project.get(), root)
        val service = refreshed(project.get())
        val walked = walks(service)
        val command = CvsOperationActivity.getInstance(project.get()).begin()
        try {
            for (name in listOf("b.txt", "c.txt")) {
                FakeWorkingCopy.fileEntry(root, name, "TBR_RELEASE")
                virtualFile(root).refresh(false, true)
                service.awaitRefresh()
            }
            assertEquals(0, walked(), "counted while the command runs")
            assertEquals("trunk", checkNotNull(service.indicator(null)).text)

            command.end()
            service.awaitRefresh()

            assertEquals(1, walked(), "the root (one directory) is counted once after the command")
            assertEquals("trunk *", checkNotNull(service.indicator(null)).text)
        } finally {
            command.end()
            service.onScanDirectory = {}
        }
    }
}
