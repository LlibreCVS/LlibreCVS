package by.devlab.cvs.branches

import by.devlab.cvs.CvsTestSession
import by.devlab.cvs.CvsTestSession.UpdateOptions
import by.devlab.cvs.TestData
import by.devlab.cvs.branches.BranchFixtures.mapToCvs
import by.devlab.cvs.branches.BranchFixtures.refreshed
import by.devlab.cvs.branches.BranchFixtures.virtualFile
import by.devlab.cvs.branches.BranchFixtures.workingCopy
import com.intellij.cvsSupport2.cvsoperations.common.FindAllRootsHelper
import com.intellij.openapi.util.Disposer
import com.intellij.testFramework.junit5.TestApplication
import com.intellij.testFramework.junit5.fixture.projectFixture
import com.intellij.testFramework.junit5.fixture.tempPathFixture
import by.devlab.vcs.FakeWorkingCopy
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.RegisterExtension
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.FileTime
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Capability cvs-branch-indicator, requirement "Indicator follows the working copy" (design decision 11): the
 * service's cache follows a switch made by the plugin against the throwaway server, and files changed on disk by
 * another program once the IDE has refreshed them. No test asks the service to refresh after the change.
 */
@TestApplication
class BranchStateRefreshTest {

    companion object {
        @JvmField
        @RegisterExtension
        val session = CvsTestSession()
    }

    private val temp = tempPathFixture()
    private val project = projectFixture(temp, openAfterCreation = true)

    @Test
    @DisplayName("Update in the IDE")
    fun updateInTheIde() {
        val module = "indicator-update"
        session.useEncoding(Charsets.UTF_8)
        val seed = session.newDirectory("$module-seed")
        TestData.write(seed.resolve("один.txt"), "один\n".toByteArray())
        session.importModule("alice", seed, module)
        session.branch(module, "BR_RELEASE")
        val a = session.checkout("alice", module, session.newDirectory("$module-a"))
        session.mapToCvs(project.get(), a)
        val service = refreshed(project.get())
        assertEquals("trunk", checkNotNull(service.indicator(null)).text)

        session.updateWith(project.get(), a, UpdateOptions(branch = "BR_RELEASE"))
        service.awaitRefresh()

        assertEquals("BR_RELEASE", checkNotNull(service.indicator(null)).text)
    }

    // Review focus: a root switched without any change to CVS/Entries (update -A of an unchanged copy).
    @Test
    @DisplayName("Change outside the IDE")
    fun changeOutsideTheIde() {
        val root = workingCopy(temp.get(), "wc", "TBR_RELEASE")
        mapToCvs(project.get(), root)
        val service = refreshed(project.get())
        assertEquals("BR_RELEASE", checkNotNull(service.indicator(null)).text)
        val entries = Files.readAllBytes(root.resolve("CVS/Entries"))
        val entriesModified = Files.getLastModifiedTime(root.resolve("CVS/Entries"))

        Files.writeString(root.resolve("CVS/Tag"), "NRELEASE_1\n")
        virtualFile(root).refresh(false, true)
        service.awaitRefresh()

        assertEquals("RELEASE_1 (tag)", checkNotNull(service.indicator(null)).text)

        Files.delete(root.resolve("CVS/Tag"))
        virtualFile(root).refresh(false, true)
        service.awaitRefresh()

        assertEquals("trunk", checkNotNull(service.indicator(null)).text)
        assertEquals(entries.toList(), Files.readAllBytes(root.resolve("CVS/Entries")).toList())
        assertEquals(entriesModified, Files.getLastModifiedTime(root.resolve("CVS/Entries")))
    }

    // Requirement "Mixed working copy": the mark follows an Entries change, and the root's state never waits for a
    // running mixed scan (code review of cvs-branch-indicator, issues 1, 4 and 7).
    @Test
    @DisplayName("Mark follows the working copy")
    fun stateDoesNotWaitForTheMixedScan() {
        val root = workingCopy(temp.get(), "wc")
        FakeWorkingCopy.fileEntry(root, "a.txt", "TBR_RELEASE")
        mapToCvs(project.get(), root)
        val service = refreshed(project.get())
        assertEquals("trunk *", checkNotNull(service.indicator(null)).text)

        // Another file on the branch arrives through the VFS: the scan starts and is held at its first directory.
        val gate = CountDownLatch(1)
        val scanStarted = CountDownLatch(1)
        service.onScanDirectory = {
            scanStarted.countDown()
            gate.await(30, TimeUnit.SECONDS)
        }
        try {
            FakeWorkingCopy.fileEntry(root, "b.txt", "TBR_RELEASE")
            virtualFile(root).refresh(false, true)
            assertTrue(scanStarted.await(30, TimeUnit.SECONDS), "the mixed scan did not start")

            // While that scan is held, the root is switched to the branch: the new state shows at once, without the
            // mark counted for the old state.
            Files.writeString(root.resolve("CVS/Tag"), "TBR_RELEASE\n")
            virtualFile(root).refresh(false, true)
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
            while (service.indicator(null)?.text != "BR_RELEASE" && System.nanoTime() < deadline) Thread.sleep(20)
            assertEquals("BR_RELEASE", checkNotNull(service.indicator(null)).text)
        } finally {
            service.onScanDirectory = {}
            gate.countDown()
        }
        service.awaitRefresh()
        assertEquals("BR_RELEASE", checkNotNull(service.indicator(null)).text)

        // A third file back on the trunk is counted against the new state.
        FakeWorkingCopy.fileEntry(root, "c.txt")
        virtualFile(root).refresh(false, true)
        service.awaitRefresh()
        assertEquals("BR_RELEASE *", checkNotNull(service.indicator(null)).text)
    }

    // Code review of cvs-branch-indicator, issue 2: CVS directories outside the CVS mappings never make the service
    // look for roots again.
    @Test
    @DisplayName("Roots are looked for only inside the mappings")
    fun rootsAreLookedForOnlyInsideTheMappings() {
        val root = workingCopy(temp.get(), "module-a")
        mapToCvs(project.get(), root)
        val service = refreshed(project.get())
        val discoveries = service.discoveries.get()

        becomeWorkingCopy(temp.get().resolve("elsewhere"), "other")
        service.awaitRefresh()
        assertEquals(discoveries, service.discoveries.get())

        // Control: the same event inside the mapping (a new directory from `update -d`) looks for the roots again.
        becomeWorkingCopy(root, "sub")
        service.awaitRefresh()
        assertEquals(discoveries + 1, service.discoveries.get())
        assertEquals(listOf("module-a"), service.roots().map { it.name })
    }

    @Test
    @DisplayName("One changed directory is read again")
    fun oneChangedDirectoryIsReadAgain() {
        val root = workingCopy(temp.get(), "wc")
        val a = subdirectory(root, "a")
        subdirectory(root, "b")
        mapToCvs(project.get(), root)
        val service = refreshed(project.get())
        assertEquals("trunk", checkNotNull(service.indicator(null)).text)
        val scanned = Collections.synchronizedList(ArrayList<Path>())
        service.onScanDirectory = { scanned.add(it) }
        try {
            FakeWorkingCopy.fileEntry(a, "a.txt", "TBR_RELEASE")
            virtualFile(root).refresh(false, true)
            service.awaitRefresh()

            assertEquals("trunk *", checkNotNull(service.indicator(null)).text)
            assertEquals(listOf(a.toRealPath()), scanned.map { it.toRealPath() })
        } finally {
            service.onScanDirectory = {}
        }
    }

    // Code review: a tracked subdirectory deleted as a whole changes no CVS/Entries, only the IDE's delete event.
    @Test
    @DisplayName("Deleted subdirectory leaves the count")
    fun deletedSubdirectoryLeavesTheCount() {
        val root = workingCopy(temp.get(), "wc")
        val a = subdirectory(root, "a")
        FakeWorkingCopy.fileEntry(a, "a.txt", "TBR_RELEASE")
        subdirectory(root, "b")
        mapToCvs(project.get(), root)
        val service = refreshed(project.get())
        assertEquals("trunk *", checkNotNull(service.indicator(null)).text)

        a.toFile().deleteRecursively()
        virtualFile(root).refresh(false, true)
        service.awaitRefresh()

        assertEquals("trunk", checkNotNull(service.indicator(null)).text)
    }

    @Test
    @DisplayName("Refresh corrects a stale count")
    fun refreshCorrectsAStaleCount() {
        val root = workingCopy(temp.get(), "wc")
        subdirectory(root, "a")
        val b = subdirectory(root, "b")
        mapToCvs(project.get(), root)
        val service = refreshed(project.get())
        assertEquals("trunk", checkNotNull(service.indicator(null)).text)

        // Changed on disk only: the IDE does not see it.
        FakeWorkingCopy.fileEntry(b, "b.txt", "TBR_RELEASE")
        service.refresh()
        service.awaitRefresh()

        assertEquals("trunk *", checkNotNull(service.indicator(null)).text)
    }

    @Test
    @DisplayName("Operation sees a change the IDE missed")
    fun operationSeesAChangeTheIdeMissed() {
        val root = workingCopy(temp.get(), "wc")
        val a = subdirectory(root, "a")
        mapToCvs(project.get(), root)
        val service = refreshed(project.get())
        val path = service.roots().single().path
        assertEquals(0, service.mixedFiles(path))

        changeOnDiskOnly(a)
        val direct = service.directCounts.get()

        assertEquals(1, service.mixedFiles(path))
        assertEquals(direct, service.directCounts.get(), "the root was walked instead of verified")
    }

    @Test
    @DisplayName("Operation does not reread unchanged directories")
    fun operationDoesNotRereadUnchangedDirectories() {
        val root = workingCopy(temp.get(), "wc")
        val a = subdirectory(root, "a")
        subdirectory(root, "b")
        mapToCvs(project.get(), root)
        val service = refreshed(project.get())
        val path = service.roots().single().path
        changeOnDiskOnly(a)
        val reads = Collections.synchronizedList(ArrayList<Path>())
        val disposable = Disposer.newDisposable()

        try {
            FindAllRootsHelper.setAdminReadListenerForTests({ reads.add(it.toRealPath()) }, disposable)
            service.mixedFiles(path)
        } finally {
            Disposer.dispose(disposable)
        }

        assertTrue(a.resolve("CVS/Entries").toRealPath() in reads, "CVS/Entries of a was not read again")
        assertEquals(emptyList<Path>(), reads.filter { !it.startsWith(a.toRealPath()) })
    }

    /**
     * Puts a file of [dir] on branch `BR_RELEASE` in its CVS/Entries on disk, with a later modification time, without
     * the IDE seeing the change.
     */
    private fun changeOnDiskOnly(dir: Path) {
        val entries = dir.resolve("CVS/Entries")
        val before = Files.getLastModifiedTime(entries)
        FakeWorkingCopy.fileEntry(dir, "a.txt", "TBR_RELEASE")
        Files.setLastModifiedTime(entries, FileTime.fromMillis(before.toMillis() + 2_000))
    }

    /** A subdirectory [name] of the working copy [parent] that [parent] tracks. */
    private fun subdirectory(parent: Path, name: String): Path {
        val repositoryPath = Files.readString(parent.resolve("CVS/Repository")).trim()
        return FakeWorkingCopy.track(
            parent,
            FakeWorkingCopy.write(Files.createDirectories(parent.resolve(name)), BranchFixtures.REPOSITORY, "$repositoryPath/$name"),
        )
    }

    /** Makes the directory [name] under [parent], already loaded in the VFS, a working copy the VFS reports. */
    private fun becomeWorkingCopy(parent: Path, name: String) {
        val dir = Files.createDirectories(parent.resolve(name))
        virtualFile(dir).children
        workingCopy(parent, name)
        virtualFile(dir).refresh(false, true)
    }
}
