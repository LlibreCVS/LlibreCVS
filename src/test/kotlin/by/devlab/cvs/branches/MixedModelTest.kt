package by.devlab.cvs.branches

import by.devlab.vcs.FakeWorkingCopy
import com.intellij.cvsSupport2.cvsoperations.common.FindAllRootsHelper
import com.intellij.openapi.util.Disposer
import com.intellij.testFramework.junit5.TestApplication
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import kotlin.io.path.createDirectories

/**
 * Capability cvs-branch-indicator, requirements "Mixed count recounts only changed directories" and "Stopped mixed
 * scan resumes", on the per-directory model (design decision 9). Marking a directory dirty stands for the IDE seeing
 * its changed admin files; each count is compared with a full [MixedScan].
 */
@TestApplication
class MixedModelTest {

    @TempDir
    lateinit var temp: Path

    private val repository = BranchFixtures.REPOSITORY

    @Test
    @DisplayName("One changed directory is read again")
    fun oneChangedDirectoryIsReadAgain() {
        val root = workingCopy()
        val a = subdirectory(root, "a")
        val b = subdirectory(root, "b")
        val model = scanned(root)
        assertEquals(0, model.count(null).files)

        FakeWorkingCopy.fileEntry(a, "a.txt", "TBR_RELEASE")
        model.markDirty(a)
        val reads = countingReads { model.run {} }

        assertEquals(1, model.count(null).files)
        assertEquals(MixedScan.count(root), model.count(null).files)
        assertEquals(emptySet<Path>(), reads.keys.filter { it.startsWith(b) }.toSet())
    }

    @Test
    @DisplayName("Newly tracked subdirectory is counted")
    fun newlyTrackedSubdirectoryIsCounted() {
        val root = workingCopy()
        subdirectory(root, "a")
        val model = scanned(root)

        val added = subdirectory(root, "added")
        FakeWorkingCopy.fileEntry(added, "n.txt", "TBR_RELEASE")
        model.markDirty(root)
        model.run {}

        assertEquals(1, model.count(null).files)
        assertEquals(MixedScan.count(root), model.count(null).files)
    }

    @Test
    @DisplayName("Subdirectory dropped from entries is not counted")
    fun subdirectoryDroppedFromEntriesIsNotCounted() {
        val root = workingCopy()
        val x = subdirectory(root, "x")
        FakeWorkingCopy.fileEntry(x, "x.txt", "TBR_RELEASE")
        val model = scanned(root)
        assertEquals(1, model.count(null).files)

        FakeWorkingCopy.logEntry(root, "R D/x////")
        model.markDirty(root)
        model.run {}

        assertEquals(0, model.count(null).files)
        assertEquals(MixedScan.count(root), model.count(null).files)
    }

    @Test
    @DisplayName("Stopped scan does not reread finished directories")
    fun stoppedScanDoesNotRereadFinishedDirectories() {
        val root = workingCopy()
        val a = subdirectory(root, "a")
        val b = subdirectory(root, "b")
        subdirectory(root, "c")
        FakeWorkingCopy.fileEntry(a, "a.txt", "TBR_RELEASE")
        FakeWorkingCopy.fileEntry(b, "b.txt", "TBR_RELEASE")
        val model = MixedModel(root)
        assertThrows(Stop::class.java) { model.run { if (it == b) throw Stop() } }

        val reads = countingReads { model.run {} }

        assertTrue(model.complete)
        assertEquals(emptySet<Path>(), reads.keys.filter { it.startsWith(a) || it.parent.parent == root }.toSet())
        assertEquals(2, model.count(null).files)
        assertEquals(MixedScan.count(root), model.count(null).files)
    }

    // Review focus: a dirty directory that is no longer a working copy leaves the count with its subtree.
    @Test
    @DisplayName("Dirty directory without a CVS directory leaves the count")
    fun dirtyDirectoryWithoutACvsDirectoryLeavesTheCount() {
        val root = workingCopy()
        val a = subdirectory(root, "a")
        FakeWorkingCopy.fileEntry(subdirectory(a, "inner"), "i.txt", "TBR_RELEASE")
        val model = scanned(root)
        assertEquals(1, model.count(null).files)

        a.resolve("CVS").toFile().deleteRecursively()
        model.markDirty(a)
        model.run {}

        assertEquals(0, model.count(null).files)
        assertEquals(MixedScan.count(root), model.count(null).files)
    }

    // Review focus: a dirty directory whose CVS/Root changed is no longer tracked by its parent.
    @Test
    @DisplayName("Dirty directory on another repository leaves the count")
    fun dirtyDirectoryOnAnotherRepositoryLeavesTheCount() {
        val root = workingCopy()
        val a = subdirectory(root, "a")
        FakeWorkingCopy.fileEntry(a, "a.txt", "TBR_RELEASE")
        val model = scanned(root)
        assertEquals(1, model.count(null).files)

        Files.writeString(a.resolve("CVS/Root"), ":ext:dev@cvs.other.invalid:/var/cvs\n")
        model.markDirty(a)
        model.run {}

        assertEquals(0, model.count(null).files)
        assertEquals(MixedScan.count(root), model.count(null).files)
    }

    // Review focus: a dirty path for a directory the stopped scan has not reached yet is read once and counted once.
    @Test
    @DisplayName("Dirty directory not yet reached is read once")
    fun dirtyDirectoryNotYetReachedIsReadOnce() {
        val root = workingCopy()
        val a = subdirectory(root, "a")
        val model = MixedModel(root)
        assertThrows(Stop::class.java) { model.run { if (it == a) throw Stop() } }

        FakeWorkingCopy.fileEntry(a, "a.txt", "TBR_RELEASE")
        model.markDirty(a)
        val reads = countingReads { model.run {} }

        assertEquals(1, reads[a.resolve("CVS/Entries")])
        assertEquals(1, model.count(null).files)
        assertEquals(MixedScan.count(root), model.count(null).files)
    }

    // Code review: entries that cannot be read for a moment (cvs rewriting them) do not empty the directory's count.
    @Test
    @DisplayName("Unreadable entries keep the directory's last count")
    fun unreadableEntriesKeepTheDirectorysLastCount() {
        val root = workingCopy()
        val a = subdirectory(root, "a")
        FakeWorkingCopy.fileEntry(a, "a.txt", "TBR_RELEASE")
        FakeWorkingCopy.fileEntry(subdirectory(a, "inner"), "i.txt", "TBR_RELEASE")
        val model = scanned(root)
        assertEquals(2, model.count(null).files)
        val entries = a.resolve("CVS/Entries")

        FileChannel.open(entries, StandardOpenOption.WRITE).use { channel ->
            channel.lock().use {
                // The lock makes reads fail only where locks are mandatory (Windows).
                assumeTrue(runCatching { Files.readAllBytes(entries) }.isFailure, "a locked file stays readable here")
                model.markDirty(a)
                model.run {}
                assertEquals(2, model.count(null).files)
            }
        }

        // Once readable again, verification reads the directory again.
        model.verify()
        val reads = countingReads { model.run {} }
        assertEquals(1, reads[entries])
        assertEquals(2, model.count(null).files)
    }

    private class Stop : RuntimeException()

    /** A model of [root] run to completion. */
    private fun scanned(root: Path): MixedModel = MixedModel(root).apply { run {} }

    /** Runs [block]; returns the read count of each admin file it read. */
    private fun countingReads(block: () -> Unit): Map<Path, Int> {
        val reads = HashMap<Path, Int>()
        val disposable = Disposer.newDisposable()
        try {
            FindAllRootsHelper.setAdminReadListenerForTests({ synchronized(reads) { reads.merge(it, 1, Int::plus) } }, disposable)
            block()
            return reads
        } finally {
            Disposer.dispose(disposable)
        }
    }

    /** A working copy `wc` of module `module` on the trunk. */
    private fun workingCopy(): Path =
        FakeWorkingCopy.write(temp.resolve("wc").createDirectories(), repository, "module")

    /** A subdirectory [name] of [parent] that [parent] tracks. */
    private fun subdirectory(parent: Path, name: String): Path {
        val repositoryPath = Files.readString(parent.resolve("CVS/Repository")).trim()
        return FakeWorkingCopy.track(
            parent, FakeWorkingCopy.write(parent.resolve(name).createDirectories(), repository, "$repositoryPath/$name"),
        )
    }
}
