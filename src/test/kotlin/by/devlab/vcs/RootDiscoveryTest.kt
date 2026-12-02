package by.devlab.vcs

import com.intellij.cvsSupport2.CvsVcs2
import com.intellij.cvsSupport2.cvsoperations.common.CvsRootDiscovery
import com.intellij.cvsSupport2.cvsoperations.common.CvsRootDiscoveryState
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.application.WriteAction
import com.intellij.openapi.module.ModuleManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.roots.ModuleRootModificationUtil
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.vcs.ProjectLevelVcsManager
import com.intellij.openapi.vcs.VcsDirectoryMapping
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.junit5.TestApplication
import com.intellij.testFramework.junit5.fixture.moduleFixture
import com.intellij.testFramework.junit5.fixture.projectFixture
import com.intellij.testFramework.junit5.fixture.tempPathFixture
import com.intellij.testFramework.runInEdtAndWait
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import java.nio.file.Files
import java.nio.file.Path
import java.util.Collections
import kotlin.io.path.createDirectories

/**
 * Requirements "Discovery reuses its last result at start", "Mapping changes are handled within their subtree" and
 * "Discovery marks only new roots dirty" of capability working-copy-detection, through the plugin's own CVS root
 * discovery as CVS activation runs it in a test project.
 *
 * Layout: the project directory is the content root of the project's only module; working copies are fake (admin
 * files only, [FakeWorkingCopy]). "At project start" is a deactivation and activation of the CVS VCS, which is what
 * opening the project runs; the stored result lives in the project's [CvsRootDiscoveryState].
 */
@TestApplication
class RootDiscoveryTest {

    private val projectPath = tempPathFixture()
    private val otherPath = tempPathFixture()
    private val project = projectFixture(projectPath, openAfterCreation = true)
    private val module = project.moduleFixture(projectPath, addPathToSourceRoot = true)
    private val disposable = Disposer.newDisposable()
    private val events = Events()

    private val repository = ":pserver:anonymous@cvs.example.invalid:/cvsroot"
    private val otherRepository = ":ext:dev@cvs.other.invalid:/var/cvs"

    @AfterEach
    fun tearDown() {
        Disposer.dispose(disposable)
    }

    @Test
    @DisplayName("First start without a stored result walks once")
    fun firstStartWithoutAStoredResultWalksOnce() {
        val first = workingCopy(projectDir().resolve("first"))
        val second = workingCopy(projectDir().resolve("second"))

        startWith(defaultMapping(), keepEvents = true)

        assertEquals(listOf(listOf(projectDir())), events.walks)
        assertEquals(setOf(first, second), publishedRoots())
        val stored = checkNotNull(storedResult())
        assertEquals(setOf(first, second), stored.roots.map(::real).toSet())
        assertEquals(setOf("", first.toString(), second.toString()), mappingDirectories(stored.resultMappings()))
    }

    @Test
    @DisplayName("Unchanged project starts without a walk")
    fun unchangedProjectStartsWithoutAWalk() {
        val first = workingCopy(projectDir().resolve("first"))
        val second = workingCopy(projectDir().resolve("second"))
        startWith(defaultMapping())
        val mappings = currentMappings()

        restart()

        assertEquals(emptyList<List<Path>>(), events.walks)
        assertEquals(mappings, currentMappings())
        assertEquals(setOf(first, second), publishedRoots())
    }

    // Review focus: stored paths written with backslashes or another drive-letter case still match.
    @Test
    @DisplayName("Stored paths with backslashes and another drive-letter case still match")
    fun storedPathsWithBackslashesAndAnotherDriveLetterCaseStillMatch() {
        val first = workingCopy(projectDir().resolve("first"))
        startWith(defaultMapping())
        val mappings = currentMappings()
        val stored = checkNotNull(storedResult())
        val respelled = { path: String -> if (path.isEmpty()) path else otherSpelling(path) }
        state().store(stored.inputMappings(),
                      stored.resultMappings().map { VcsDirectoryMapping(respelled(it.directory), it.vcs) },
                      stored.walked.map(respelled), stored.roots.map(respelled))

        restart()

        assertEquals(emptyList<List<Path>>(), events.walks)
        assertEquals(mappings, currentMappings())
        assertEquals(setOf(first), publishedRoots())
    }

    @Test
    @DisplayName("A stored root that lost its admin files is walked alone")
    fun aStoredRootThatLostItsAdminFilesIsWalkedAlone() {
        val old = workingCopy(projectDir().resolve("old"))
        val kept = workingCopy(projectDir().resolve("kept"))
        startWith(defaultMapping())
        deleteAdminFiles(old)
        val x = workingCopy(old.resolve("x"))
        val y = workingCopy(old.resolve("y"), otherRepository)

        restart()

        assertEquals(listOf(listOf(old)), events.walks)
        assertEquals(setOf(kept, x, y), publishedRoots())
        assertEquals(setOf(kept, x, y), checkNotNull(storedResult()).roots.map(::real).toSet())
    }

    @Test
    @DisplayName("A stored root that became a tracked subdirectory is collapsed")
    fun aStoredRootThatBecameATrackedSubdirectoryIsCollapsed() {
        val top = workingCopy(projectDir().resolve("top"))
        val child = FakeWorkingCopy.write(top.resolve("child").createDirectories(), repository, "module/top/child")
        startWith(cvsMapping(top))
        assertEquals(setOf(top.toString(), child.toString()), mappingDirectories(currentMappings()))
        FakeWorkingCopy.track(top, child)

        restart()

        assertEquals(emptyList<List<Path>>(), events.walks)
        assertEquals(setOf(top.toString()), mappingDirectories(currentMappings()))
        assertEquals(setOf(top), publishedRoots())
    }

    @Test
    @DisplayName("Start-up without a walk marks nothing dirty")
    fun startUpWithoutAWalkMarksNothingDirty() {
        workingCopy(projectDir().resolve("first"))
        startWith(defaultMapping())

        restart()

        assertEquals(emptyList<List<Path>>(), events.walks)
        assertEquals(emptyList<Path>(), events.dirty)
    }

    @Test
    @DisplayName("Mappings reverted to the stored input are expanded without a walk")
    fun mappingsRevertedToTheStoredInputAreExpandedWithoutAWalk() {
        val first = workingCopy(projectDir().resolve("first"))
        val second = workingCopy(projectDir().resolve("second"))
        startWith(defaultMapping())
        val expanded = currentMappings()

        restart { setMappings(defaultMapping()) }

        assertEquals(emptyList<List<Path>>(), events.walks)
        assertEquals(expanded, currentMappings())
        assertEquals(setOf(first, second), publishedRoots())
    }

    @Test
    @DisplayName("Added tracked subdirectory mapping is collapsed without a walk")
    fun addedTrackedSubdirectoryMappingIsCollapsedWithoutAWalk() {
        val top = workingCopy(projectDir().resolve("top"))
        val agreement = trackedSubdirectory(top, "agreement")
        startWith(cvsMapping(top))

        change(cvsMapping(top) + cvsMapping(agreement))

        assertEquals(emptyList<List<Path>>(), events.walks)
        assertEquals(setOf(top.toString()), mappingDirectories(currentMappings()))
        assertEquals(setOf(top), publishedRoots())
    }

    @Test
    @DisplayName("Added checkout mapping walks only its directory")
    fun addedCheckoutMappingWalksOnlyItsDirectory() {
        val top = workingCopy(projectDir().resolve("top"))
        val extra = workingCopy(projectDir().resolve("extra"))
        val nested = FakeWorkingCopy.track(extra, workingCopy(extra.resolve("lib"), otherRepository))
        startWith(cvsMapping(top))

        change(cvsMapping(top) + cvsMapping(extra))

        assertEquals(listOf(listOf(extra)), events.walks)
        assertEquals(setOf(top, extra, nested), publishedRoots())
    }

    @Test
    @DisplayName("Removed mapping needs no walk")
    fun removedMappingNeedsNoWalk() {
        val first = workingCopy(projectDir().resolve("first"))
        val second = workingCopy(projectDir().resolve("second"))
        startWith(cvsMapping(first) + cvsMapping(second))

        change(cvsMapping(first))

        assertEquals(emptyList<List<Path>>(), events.walks)
        assertEquals(setOf(first), publishedRoots())
    }

    @Test
    @DisplayName("New content root is walked alone")
    fun newContentRootIsWalkedAlone() {
        workingCopy(projectDir().resolve("first"))
        val otherRoot = real(otherPath.get())
        val other = workingCopy(otherRoot.resolve("wc"))
        startWith(defaultMapping())

        addModule(otherRoot)
        awaitCompletion()

        assertEquals(listOf(listOf(otherRoot)), events.walks)
        assertEquals(true, other in publishedRoots(), "${publishedRoots()}")
    }

    @Test
    @DisplayName("Walk marks only newly published roots dirty")
    fun walkMarksOnlyNewlyPublishedRootsDirty() {
        val top = workingCopy(projectDir().resolve("top"))
        val extra = workingCopy(projectDir().resolve("extra"))
        startWith(cvsMapping(top))

        change(cvsMapping(top) + cvsMapping(extra))

        assertEquals(listOf(listOf(extra)), events.walks)
        assertEquals(setOf(extra), events.dirty.toSet())
    }

    // Review focus: mappings that change while a walk runs drop its result; the new mappings are planned against the
    // stored result, not against the dropped one.
    @Test
    @DisplayName("Mappings changed during a walk are planned against the stored result")
    fun mappingsChangedDuringAWalkArePlannedAgainstTheStoredResult() {
        val top = workingCopy(projectDir().resolve("top"))
        val extra = workingCopy(projectDir().resolve("extra"))
        val more = workingCopy(projectDir().resolve("more"))
        startWith(cvsMapping(top))
        var changed = false
        events.onVisit = { _ ->
            if (!changed) {
                changed = true
                val latest = cvsMapping(top) + cvsMapping(extra) + cvsMapping(more)
                val application = ApplicationManager.getApplication()
                if (application.isDispatchThread) ProjectLevelVcsManager.getInstance(project()).directoryMappings = latest
                else application.invokeAndWait({ ProjectLevelVcsManager.getInstance(project()).directoryMappings = latest },
                                               ModalityState.any())
            }
        }

        change(cvsMapping(top) + cvsMapping(extra))

        assertEquals(listOf(listOf(extra), listOf(extra, more)), events.walks)
        assertEquals(setOf(top, extra, more), publishedRoots())
        assertEquals(setOf(top, extra, more), checkNotNull(storedResult()).roots.map(::real).toSet())
    }

    // ---------------------------------------------------------------------------------------------------------------

    /** Collects what the discovery reports through its test listener. */
    private class Events : CvsRootDiscovery.TestListener {
        val walks: MutableList<List<Path>> = Collections.synchronizedList(ArrayList())
        val dirty: MutableList<Path> = Collections.synchronizedList(ArrayList())
        val completions: MutableList<List<Path>> = Collections.synchronizedList(ArrayList())
        @Volatile var onVisit: (Path) -> Unit = {}

        override fun visiting(directory: Path) {
            onVisit(directory)
        }

        override fun walked(containers: List<Path>, directories: Int) {
            walks.add(containers.map(::real))
        }

        override fun markedDirty(roots: List<Path>) {
            dirty.addAll(roots.map(::real))
        }

        override fun completed(roots: List<Path>) {
            completions.add(roots.map(::real))
        }

        fun clear() {
            walks.clear()
            dirty.clear()
            completions.clear()
        }
    }

    private fun projectDir(): Path {
        module.get()
        return real(projectPath.get())
    }

    private fun workingCopy(dir: Path, root: String = repository): Path =
        real(FakeWorkingCopy.write(dir.createDirectories(), root, "module/${dir.fileName}"))

    private fun deleteAdminFiles(dir: Path) {
        Files.walk(dir.resolve("CVS")).use { paths -> paths.sorted(Comparator.reverseOrder()).forEach(Files::delete) }
    }

    private fun defaultMapping() = listOf(VcsDirectoryMapping("", "CVS"))

    private fun cvsMapping(dir: Path) = listOf(VcsDirectoryMapping(vfsPath(dir), "CVS"))

    private fun vfsPath(dir: Path): String =
        checkNotNull(LocalFileSystem.getInstance().refreshAndFindFileByNioFile(dir)) { "no VFS file for $dir" }.path

    private fun discovery(): CvsRootDiscovery = CvsVcs2.getInstance(project()).rootDiscoveryForTests

    private fun project(): Project = project.get()

    private fun state(): CvsRootDiscoveryState = project().getService(CvsRootDiscoveryState::class.java)

    private fun storedResult(): CvsRootDiscoveryState.Result? = state().result

    private fun currentMappings(): List<VcsDirectoryMapping> =
        ProjectLevelVcsManager.getInstance(project()).directoryMappings.toList()

    /** Replaces the mappings with [mappings] and waits for the discovery they start to complete. */
    private fun change(mappings: List<VcsDirectoryMapping>) {
        setMappings(mappings)
        awaitCompletion()
    }

    /** Adds a module whose only content root is [contentRoot]. */
    private fun addModule(contentRoot: Path) {
        runInEdtAndWait {
            val module = WriteAction.computeAndWait<com.intellij.openapi.module.Module, Throwable> {
                ModuleManager.getInstance(project()).newModule(contentRoot.resolve("other.iml"), "JAVA_MODULE")
            }
            ModuleRootModificationUtil.addContentRoot(module, vfsPath(contentRoot))
        }
    }

    /** `<parent>/<name>`, a working-copy directory listed in [parent]'s entries whose repository continues its own. */
    private fun trackedSubdirectory(parent: Path, name: String): Path {
        val parentRepository = Files.readString(parent.resolve("CVS/Repository")).trim().trimEnd('/')
        val child = FakeWorkingCopy.write(parent.resolve(name).createDirectories(), repository, "$parentRepository/$name")
        return real(FakeWorkingCopy.track(parent, child))
    }

    private fun setMappings(mappings: List<VcsDirectoryMapping>) {
        runInEdtAndWait { ProjectLevelVcsManager.getInstance(project()).directoryMappings = mappings }
    }

    /**
     * Maps the project with [mappings], which activates CVS, and waits for the first discovery to complete; then
     * forgets what it reported unless [keepEvents].
     */
    private fun startWith(mappings: List<VcsDirectoryMapping>, keepEvents: Boolean = false) {
        projectDir()
        discovery().setTestListenerForTests(events, disposable)
        setMappings(mappings)
        awaitCompletion()
        if (!keepEvents) events.clear()
    }

    /**
     * Deactivates and activates the root discovery as `CvsVcs2.deactivate` and `CvsVcs2.activate` do when the project
     * is closed and opened, running [whileClosed] in between. (The discovery is driven directly: the CVS deletion
     * listener that `CvsVcs2.activate` also starts cannot be started a second time in one session.)
     */
    private fun restart(whileClosed: () -> Unit = {}) {
        runInEdtAndWait {
            discovery().deactivate()
            PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()
        }
        whileClosed()
        runInEdtAndWait { discovery().activate() }
        awaitCompletion()
    }

    private fun awaitCompletion() {
        val deadline = System.currentTimeMillis() + 30_000
        while (events.completions.isEmpty()) {
            check(System.currentTimeMillis() < deadline) { "no CVS root discovery completed within 30 s" }
            runInEdtAndWait { PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue() }
            Thread.sleep(20)
        }
        // Lets the mapping events of the publication arrive.
        repeat(5) {
            runInEdtAndWait { PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue() }
            Thread.sleep(20)
        }
    }

    private fun publishedRoots(): Set<Path> = events.completions.last().toSet()

    private fun mappingDirectories(mappings: List<VcsDirectoryMapping>): Set<String> =
        mappings.map { if (it.isDefaultMapping) "" else real(Path.of(it.directory)).toString() }.toSet()

    companion object {
        fun real(path: Path): Path = path.toRealPath()

        fun real(path: String): Path = Path.of(path).toRealPath()

        /** [path] with backslashes and the drive letter in the other case (Windows), or unchanged elsewhere. */
        fun otherSpelling(path: String): String {
            val back = path.replace('/', '\\')
            if (back.length < 2 || back[1] != ':') return path
            val drive = back[0]
            return (if (drive.isUpperCase()) drive.lowercaseChar() else drive.uppercaseChar()) + back.substring(1)
        }
    }
}
