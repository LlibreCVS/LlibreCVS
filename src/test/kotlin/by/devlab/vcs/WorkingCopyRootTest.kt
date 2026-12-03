package by.devlab.vcs

import com.intellij.cvsSupport2.config.CvsApplicationLevelConfiguration
import com.intellij.cvsSupport2.cvsoperations.common.FindAllRootsHelper
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.vcs.VcsRootChecker
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.testFramework.junit5.TestApplication
import by.devlab.cvs.branches.TrackedDirectories
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeFalse
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.channels.FileChannel
import java.nio.charset.Charset
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import kotlin.io.path.createDirectories

/**
 * Requirements "Working-copy roots follow the CVS entries", "Tracked subdirectories belong to the parent's
 * root", "Non-ASCII directory names match in the usual CVS encodings" and "Directory names match regardless of case
 * where the file system ignores case" of capability working-copy-detection,
 * through the CVS root checker that the plugin registers with the platform; requirement "A walk reads each
 * directory's admin files once" through the walk of the plugin's root discovery; requirement "Unreadable entries do not
 * fail detection" through the tracked-subdirectory listing.
 */
@TestApplication
class WorkingCopyRootTest {

    @TempDir
    lateinit var temp: Path

    private val repository = ":pserver:anonymous@cvs.example.invalid:/cvsroot"
    private val otherRepository = ":ext:dev@cvs.other.invalid:/var/cvs"
    private val windows1251 = Charset.forName("windows-1251")

    @Test
    @DisplayName("Top directory of a working copy is a root")
    fun topDirectoryOfAWorkingCopyIsARoot() {
        val top = topWorkingCopy()

        assertTrue(isRoot(top))
    }

    @Test
    @DisplayName("Untracked nested checkout of the same repository is a root")
    fun untrackedNestedCheckoutOfTheSameRepositoryIsARoot() {
        val top = topWorkingCopy()
        val nested = FakeWorkingCopy.write(top.resolve("src").createDirectories(), repository, "module/src")

        assertTrue(isRoot(nested))
    }

    @Test
    @DisplayName("Nested working copy of another repository is a root")
    fun nestedWorkingCopyOfAnotherRepositoryIsARoot() {
        val top = topWorkingCopy()
        val nested = FakeWorkingCopy.write(top.resolve("lib").createDirectories(), otherRepository, "module/lib")
        FakeWorkingCopy.track(top, nested)

        assertTrue(isRoot(nested))
    }

    @Test
    @DisplayName("Subdirectory of another module path is a root")
    fun subdirectoryOfAnotherModulePathIsARoot() {
        val top = topWorkingCopy()
        val other = FakeWorkingCopy.write(top.resolve("lib").createDirectories(), repository, "vendor/lib")
        FakeWorkingCopy.track(top, other)

        assertTrue(isRoot(other))
    }

    @Test
    @DisplayName("Directory without complete CVS admin files is not a root")
    fun directoryWithoutCompleteCvsAdminFilesIsNotARoot() {
        val plain = temp.resolve("plain").createDirectories()
        val withoutEntries = FakeWorkingCopy.write(temp.resolve("no-entries").createDirectories(), repository)
        Files.delete(withoutEntries.resolve("CVS/Entries"))
        val withoutRoot = FakeWorkingCopy.write(temp.resolve("no-root").createDirectories(), repository)
        Files.delete(withoutRoot.resolve("CVS/Root"))
        val withoutRepository = FakeWorkingCopy.write(temp.resolve("no-repository").createDirectories(), repository)
        Files.delete(withoutRepository.resolve("CVS/Repository"))
        val rootIsDirectory = FakeWorkingCopy.write(temp.resolve("root-dir").createDirectories(), repository)
        Files.delete(rootIsDirectory.resolve("CVS/Root"))
        rootIsDirectory.resolve("CVS/Root").createDirectories()

        for (dir in listOf(plain, withoutEntries, withoutRoot, withoutRepository, rootIsDirectory)) {
            assertFalse(isRoot(dir), "$dir")
        }
    }

    @Test
    @DisplayName("Tracked subdirectory is not a root")
    fun trackedSubdirectoryIsNotARoot() {
        val top = topWorkingCopy()
        val src = FakeWorkingCopy.track(top, FakeWorkingCopy.write(top.resolve("src").createDirectories(), repository, "module/src"))

        assertFalse(isRoot(src))
    }

    @Test
    @DisplayName("Unreadable Entries does not fail the check")
    fun unreadableEntriesDoesNotFailTheCheck() {
        val top = topWorkingCopy()
        FakeWorkingCopy.track(top, FakeWorkingCopy.write(top.resolve("src").createDirectories(), repository, "module/src"))
        val entries = top.resolve("CVS/Entries")

        FileChannel.open(entries, StandardOpenOption.WRITE).use { channel ->
            channel.lock().use {
                // The lock makes reads fail only where locks are mandatory (Windows).
                assumeTrue(runCatching { Files.readAllBytes(entries) }.isFailure, "a locked file stays readable here")
                assertEquals(emptyList<Path>(), TrackedDirectories.of(top))
            }
        }
    }

    @Test
    @DisplayName("Line endings and trailing slashes do not matter")
    fun lineEndingsAndTrailingSlashesDoNotMatter() {
        val top = FakeWorkingCopy.write(temp.resolve("wc").createDirectories(), repository, "module/", lineEnding = "\r\n")
        val src = FakeWorkingCopy.write(top.resolve("src").createDirectories(), repository, "module/src", lineEnding = "\n")
        FakeWorkingCopy.track(top, src)

        assertFalse(isRoot(src))
    }

    @Test
    @DisplayName("Cyrillic subdirectory with UTF-8 entries is not a root")
    fun cyrillicSubdirectoryWithUtf8EntriesIsNotARoot() {
        val top = topWorkingCopy()
        val sub = FakeWorkingCopy.write(top.resolve("исходники").createDirectories(), repository, "module/исходники")
        FakeWorkingCopy.track(top, sub)

        assertFalse(isRoot(sub))
    }

    @Test
    @DisplayName("Cyrillic subdirectory with windows-1251 entries is not a root")
    fun cyrillicSubdirectoryWithWindows1251EntriesIsNotARoot() {
        val top = topWorkingCopy()
        val sub = FakeWorkingCopy.write(
            top.resolve("исходники").createDirectories(), repository, "module/исходники", charset = windows1251,
        )
        FakeWorkingCopy.track(top, sub, windows1251)

        withCvsEncoding("windows-1251") {
            assertFalse(isRoot(sub))
        }
    }

    // Review focus: mixed encodings.
    @Test
    @DisplayName("Mixed encodings do not break the check")
    fun mixedEncodingsDoNotBreakTheCheck() {
        val top = topWorkingCopy()
        val utf8Entries = FakeWorkingCopy.write(
            top.resolve("исходники").createDirectories(), repository, "module/исходники", charset = windows1251,
        )
        FakeWorkingCopy.track(top, utf8Entries, Charsets.UTF_8)
        val cp1251Entries = FakeWorkingCopy.write(
            top.resolve("документы").createDirectories(), repository, "module/документы", charset = Charsets.UTF_8,
        )
        FakeWorkingCopy.track(top, cp1251Entries, windows1251)

        withCvsEncoding("windows-1251") {
            assertFalse(isRoot(utf8Entries))
            assertFalse(isRoot(cp1251Entries))
        }
    }

    // Proves the CVS-settings candidate on its own: no workstation uses KOI8-R as its native encoding, and UTF-8
    // decodes these bytes to something else (the windows-1251 test could also pass through native.encoding).
    @Test
    @DisplayName("Configured encoding is used for directory names")
    fun configuredEncodingIsUsedForDirectoryNames() {
        val koi8r = Charset.forName("KOI8-R")
        val top = topWorkingCopy()
        val sub = FakeWorkingCopy.write(
            top.resolve("исходники").createDirectories(), repository, "module/исходники", charset = koi8r,
        )
        FakeWorkingCopy.track(top, sub, koi8r)

        assertTrue(isRoot(sub), "without the setting the KOI8-R name must not match")
        withCvsEncoding("KOI8-R") {
            assertFalse(isRoot(sub))
        }
    }

    @Test
    @DisplayName("Subdirectory added in Entries.Log is not a root")
    fun subdirectoryAddedInEntriesLogIsNotARoot() {
        val top = topWorkingCopy()
        val src = FakeWorkingCopy.write(top.resolve("src").createDirectories(), repository, "module/src")
        FakeWorkingCopy.logEntry(top, "A D/src////")

        assertFalse(isRoot(src))
    }

    @Test
    @DisplayName("Subdirectory removed in Entries.Log is a root")
    fun subdirectoryRemovedInEntriesLogIsARoot() {
        val top = topWorkingCopy()
        val src = FakeWorkingCopy.track(top, FakeWorkingCopy.write(top.resolve("src").createDirectories(), repository, "module/src"))
        FakeWorkingCopy.logEntry(top, "R D/src////")

        assertTrue(isRoot(src))
    }

    // Review focus: Entries.Log order.
    @Test
    @DisplayName("Last Entries.Log line wins")
    fun lastEntriesLogLineWins() {
        val top = topWorkingCopy()
        val src = FakeWorkingCopy.write(top.resolve("src").createDirectories(), repository, "module/src")
        FakeWorkingCopy.logEntry(top, "A D/src////")
        FakeWorkingCopy.logEntry(top, "R D/src////")
        FakeWorkingCopy.logEntry(top, "A D/src////")

        assertFalse(isRoot(src))
    }

    @Test
    @DisplayName("Subdirectory whose repository differs in case is not a root")
    fun subdirectoryWhoseRepositoryDiffersInCaseIsNotARoot() {
        val top = topWorkingCopy()
        assumeTrue(Files.exists(top.resolve("cvs")), "needs a case-insensitive file system")
        val tin = twoSpellings(top)

        assertFalse(isRoot(tin))
        assertEquals(listOf(tin), TrackedDirectories.of(top))
    }

    @Test
    @DisplayName("Subdirectory whose repository differs in case is a root on a case-sensitive file system")
    fun subdirectoryWhoseRepositoryDiffersInCaseIsARootOnACaseSensitiveFileSystem() {
        val top = temp.resolve("wc").createDirectories()
        if (System.getProperty("os.name").startsWith("Windows")) {
            val fsutil = ProcessBuilder("fsutil", "file", "setCaseSensitiveInfo", top.toString(), "enable")
                .redirectErrorStream(true).start()
            fsutil.inputStream.readAllBytes()
            assumeTrue(fsutil.waitFor() == 0, "fsutil cannot make the directory case-sensitive")
        }
        FakeWorkingCopy.write(top, repository, "module")
        assumeFalse(Files.exists(top.resolve("cvs")), "the directory did not become case-sensitive")
        val tin = twoSpellings(top)

        assertTrue(isRoot(tin))
        assertEquals(emptyList<Path>(), TrackedDirectories.of(top))
    }

    @Test
    @DisplayName("Parent admin files are read once for all children")
    fun parentAdminFilesAreReadOnceForAllChildren() {
        val top = topWorkingCopy()
        for (i in 0 until 50) trackedSubdirectory(top, "dir$i")

        val (roots, reads) = walkCountingReads(listOf(top))

        assertEquals(listOf(normalized(top)), roots)
        for (file in listOf("Entries", "Entries.Log", "Repository", "Root")) {
            val count = reads[normalized(top.resolve("CVS/$file"))] ?: 0
            assertTrue(count <= 1, "CVS/$file of the top directory read $count times")
        }
    }

    @Test
    @DisplayName("Subdirectory admin files are read once")
    fun subdirectoryAdminFilesAreReadOnce() {
        val top = topWorkingCopy()
        val a = trackedSubdirectory(top, "a")
        trackedSubdirectory(a, "b")

        val (roots, reads) = walkCountingReads(listOf(top))

        assertEquals(listOf(normalized(top)), roots)
        for (file in listOf("Entries", "Entries.Log", "Repository", "Root")) {
            val count = reads[normalized(a.resolve("CVS/$file"))] ?: 0
            assertTrue(count <= 1, "CVS/$file of a read $count times")
        }
    }

    // Review focus: a child that is also a walk container does not make the walk drop its parent's admin data early,
    // and the parent's other tracked children are still recognized.
    @Test
    @DisplayName("Tracked children are recognized when one sibling is a walk container")
    fun trackedChildrenAreRecognizedWhenOneSiblingIsAWalkContainer() {
        val top = topWorkingCopy()
        val first = trackedSubdirectory(top, "a")
        val second = trackedSubdirectory(top, "b")
        trackedSubdirectory(second, "inner")
        trackedSubdirectory(top, "c")

        val (roots, reads) = walkCountingReads(listOf(first, top))

        assertEquals(listOf(normalized(top), normalized(first)), roots)
        for (file in listOf("Entries", "Entries.Log", "Repository", "Root")) {
            val count = reads[normalized(top.resolve("CVS/$file"))] ?: 0
            assertTrue(count <= 1, "CVS/$file of the top directory read $count times")
        }
    }

    @Test
    @DisplayName("Tracked subdirectory stays tracked while the parent's Entries is replaced")
    fun trackedSubdirectoryStaysTrackedWhileTheParentsEntriesIsReplaced() {
        val top = topWorkingCopy()
        val src = trackedSubdirectory(top, "src")
        // javacvs writes the new entries to Entries~ and moves it over Entries; on Windows Entries is missing meanwhile.
        Files.move(top.resolve("CVS/Entries"), top.resolve("CVS/Entries~"))

        assertFalse(isRoot(src))
        assertEquals(listOf(src), TrackedDirectories.of(top))
        assertEquals(listOf(normalized(top)), walkCountingReads(listOf(top)).first)
    }

    @Test
    @DisplayName("Directory whose Entries is being replaced is a working-copy root")
    fun directoryWhoseEntriesIsBeingReplacedIsAWorkingCopyRoot() {
        val top = topWorkingCopy()
        Files.move(top.resolve("CVS/Entries"), top.resolve("CVS/Entries~"))

        assertTrue(isRoot(top))
        assertTrue(TrackedDirectories.isWorkingCopyDirectory(top))
    }

    @Test
    @DisplayName("Entries in place wins over Entries~")
    fun entriesInPlaceWinsOverEntriesTilde() {
        val top = topWorkingCopy()
        val src = trackedSubdirectory(top, "src")
        Files.write(top.resolve("CVS/Entries~"), ByteArray(0))

        assertFalse(isRoot(src))
        assertEquals(listOf(src), TrackedDirectories.of(top))
    }

    /** `<parent>/<name>`, a working-copy directory listed in [parent]'s entries whose repository continues its own. */
    private fun trackedSubdirectory(parent: Path, name: String): Path {
        val parentRepository = Files.readString(parent.resolve("CVS/Repository")).trim().trimEnd('/')
        val child = FakeWorkingCopy.write(parent.resolve(name).createDirectories(), repository, "$parentRepository/$name")
        return FakeWorkingCopy.track(parent, child)
    }

    private fun normalized(path: Path): Path = path.toAbsolutePath().normalize()

    /** Walks [containers] as the plugin's root discovery does; returns the roots and the read count of each admin file. */
    private fun walkCountingReads(containers: List<Path>): Pair<List<Path>, Map<Path, Int>> {
        val reads = HashMap<Path, Int>()
        val disposable = Disposer.newDisposable()
        try {
            FindAllRootsHelper.setAdminReadListenerForTests({ file -> reads.merge(normalized(file), 1, Int::plus) }, disposable)
            val result = FindAllRootsHelper.findVersionedPathsUnder(containers, object : FindAllRootsHelper.ScanProgress {
                override fun checkCanceled() {}
                override fun onDirectory(directory: Path, scannedDirectories: Int, rootsFound: Int) {}
            })
            return result.roots to reads
        } finally {
            Disposer.dispose(disposable)
        }
    }

    /** A subdirectory `TIN` of [top] with the repository `module/tin`, its parent listing both `TIN` and `tin`. */
    private fun twoSpellings(top: Path): Path {
        val tin = FakeWorkingCopy.write(top.resolve("TIN").createDirectories(), repository, "module/tin")
        Files.writeString(top.resolve("CVS/Entries"), "D/TIN////\nD/tin////\n")
        return tin
    }

    /** The top directory `wc` of a working copy of module `module`. */
    private fun topWorkingCopy(): Path =
        FakeWorkingCopy.write(temp.resolve("wc").createDirectories(), repository, "module")

    /** Asks the CVS root checker registered with the platform whether [dir] is a working-copy root. */
    private fun isRoot(dir: Path): Boolean {
        val checker = VcsRootChecker.EXTENSION_POINT_NAME.extensionList.single { it.supportedVcs.name == "CVS" }
        val file = checkNotNull(LocalFileSystem.getInstance().refreshAndFindFileByNioFile(dir)) { "no VFS file for $dir" }
        return checker.isRoot(file)
    }

    /** Runs [block] with the plugin's CVS encoding setting set to [encoding], then restores the setting. */
    private fun withCvsEncoding(encoding: String, block: () -> Unit) {
        val configuration = CvsApplicationLevelConfiguration.getInstance()
        val previous = configuration.ENCODING
        configuration.ENCODING = encoding
        try {
            block()
        } finally {
            configuration.ENCODING = previous
        }
    }
}
