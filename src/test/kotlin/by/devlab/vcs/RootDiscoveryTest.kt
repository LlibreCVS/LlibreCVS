package by.devlab.vcs

import by.devlab.vcs.DiscoveryProbe.Companion.cvsMapping
import by.devlab.vcs.DiscoveryProbe.Companion.defaultMapping
import by.devlab.vcs.DiscoveryProbe.Companion.real
import by.devlab.vcs.DiscoveryProbe.Companion.vfsPath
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
    private val probe = DiscoveryProbe({ project.get() }, disposable)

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

        probe.startWith(defaultMapping(), keepEvents = true)

        assertEquals(listOf(listOf(projectDir())), probe.walks)
        assertEquals(setOf(first, second), probe.publishedRoots())
        val stored = checkNotNull(storedResult())
        assertEquals(setOf(first, second), stored.roots.map(::real).toSet())
        assertEquals(setOf("", first.toString(), second.toString()), mappingDirectories(stored.resultMappings()))
    }

    @Test
    @DisplayName("Unchanged project starts without a walk")
    fun unchangedProjectStartsWithoutAWalk() {
        val first = workingCopy(projectDir().resolve("first"))
        val second = workingCopy(projectDir().resolve("second"))
        probe.startWith(defaultMapping())
        val mappings = probe.currentMappings()

        probe.restart()

        assertEquals(emptyList<List<Path>>(), probe.walks)
        assertEquals(mappings, probe.currentMappings())
        assertEquals(setOf(first, second), probe.publishedRoots())
    }

    // Review focus: stored paths written with backslashes or another drive-letter case still match.
    @Test
    @DisplayName("Stored paths with backslashes and another drive-letter case still match")
    fun storedPathsWithBackslashesAndAnotherDriveLetterCaseStillMatch() {
        val first = workingCopy(projectDir().resolve("first"))
        probe.startWith(defaultMapping())
        val mappings = probe.currentMappings()
        val stored = checkNotNull(storedResult())
        val respelled = { path: String -> if (path.isEmpty()) path else otherSpelling(path) }
        state().store(stored.inputMappings(),
                      stored.resultMappings().map { VcsDirectoryMapping(respelled(it.directory), it.vcs) },
                      stored.walked.map(respelled), stored.roots.map(respelled))

        probe.restart()

        assertEquals(emptyList<List<Path>>(), probe.walks)
        assertEquals(mappings, probe.currentMappings())
        assertEquals(setOf(first), probe.publishedRoots())
    }

    @Test
    @DisplayName("A stored root that lost its admin files is walked alone")
    fun aStoredRootThatLostItsAdminFilesIsWalkedAlone() {
        val old = workingCopy(projectDir().resolve("old"))
        val kept = workingCopy(projectDir().resolve("kept"))
        probe.startWith(defaultMapping())
        deleteAdminFiles(old)
        val x = workingCopy(old.resolve("x"))
        val y = workingCopy(old.resolve("y"), otherRepository)

        probe.restart()

        assertEquals(listOf(listOf(old)), probe.walks)
        assertEquals(setOf(kept, x, y), probe.publishedRoots())
        assertEquals(setOf(kept, x, y), checkNotNull(storedResult()).roots.map(::real).toSet())
    }

    @Test
    @DisplayName("A stored root that became a tracked subdirectory is collapsed")
    fun aStoredRootThatBecameATrackedSubdirectoryIsCollapsed() {
        val top = workingCopy(projectDir().resolve("top"))
        val child = FakeWorkingCopy.write(top.resolve("child").createDirectories(), repository, "module/top/child")
        probe.startWith(cvsMapping(top))
        assertEquals(setOf(top.toString(), child.toString()), mappingDirectories(probe.currentMappings()))
        FakeWorkingCopy.track(top, child)

        probe.restart()

        assertEquals(emptyList<List<Path>>(), probe.walks)
        assertEquals(setOf(top.toString()), mappingDirectories(probe.currentMappings()))
        assertEquals(setOf(top), probe.publishedRoots())
    }

    @Test
    @DisplayName("Start-up without a walk marks nothing dirty")
    fun startUpWithoutAWalkMarksNothingDirty() {
        workingCopy(projectDir().resolve("first"))
        probe.startWith(defaultMapping())

        probe.restart()

        assertEquals(emptyList<List<Path>>(), probe.walks)
        assertEquals(emptyList<Path>(), probe.dirty)
    }

    @Test
    @DisplayName("Mappings reverted to the stored input are expanded without a walk")
    fun mappingsRevertedToTheStoredInputAreExpandedWithoutAWalk() {
        val first = workingCopy(projectDir().resolve("first"))
        val second = workingCopy(projectDir().resolve("second"))
        probe.startWith(defaultMapping())
        val expanded = probe.currentMappings()

        probe.restart { probe.setMappings(defaultMapping()) }

        assertEquals(emptyList<List<Path>>(), probe.walks)
        assertEquals(expanded, probe.currentMappings())
        assertEquals(setOf(first, second), probe.publishedRoots())
    }

    @Test
    @DisplayName("Added tracked subdirectory mapping is collapsed without a walk")
    fun addedTrackedSubdirectoryMappingIsCollapsedWithoutAWalk() {
        val top = workingCopy(projectDir().resolve("top"))
        val agreement = trackedSubdirectory(top, "agreement")
        probe.startWith(cvsMapping(top))

        probe.change(cvsMapping(top) + cvsMapping(agreement))

        assertEquals(emptyList<List<Path>>(), probe.walks)
        assertEquals(setOf(top.toString()), mappingDirectories(probe.currentMappings()))
        assertEquals(setOf(top), probe.publishedRoots())
    }

    @Test
    @DisplayName("Added checkout mapping walks only its directory")
    fun addedCheckoutMappingWalksOnlyItsDirectory() {
        val top = workingCopy(projectDir().resolve("top"))
        val extra = workingCopy(projectDir().resolve("extra"))
        val nested = FakeWorkingCopy.track(extra, workingCopy(extra.resolve("lib"), otherRepository))
        probe.startWith(cvsMapping(top))

        probe.change(cvsMapping(top) + cvsMapping(extra))

        assertEquals(listOf(listOf(extra)), probe.walks)
        assertEquals(setOf(top, extra, nested), probe.publishedRoots())
    }

    @Test
    @DisplayName("Removed mapping needs no walk")
    fun removedMappingNeedsNoWalk() {
        val first = workingCopy(projectDir().resolve("first"))
        val second = workingCopy(projectDir().resolve("second"))
        probe.startWith(cvsMapping(first) + cvsMapping(second))

        probe.change(cvsMapping(first))

        assertEquals(emptyList<List<Path>>(), probe.walks)
        assertEquals(setOf(first), probe.publishedRoots())
    }

    @Test
    @DisplayName("New content root is walked alone")
    fun newContentRootIsWalkedAlone() {
        workingCopy(projectDir().resolve("first"))
        val otherRoot = real(otherPath.get())
        val other = workingCopy(otherRoot.resolve("wc"))
        probe.startWith(defaultMapping())

        addModule(otherRoot)
        probe.awaitCompletion()

        assertEquals(listOf(listOf(otherRoot)), probe.walks)
        assertEquals(true, other in probe.publishedRoots(), "${probe.publishedRoots()}")
    }

    @Test
    @DisplayName("Walk marks only newly published roots dirty")
    fun walkMarksOnlyNewlyPublishedRootsDirty() {
        val top = workingCopy(projectDir().resolve("top"))
        val extra = workingCopy(projectDir().resolve("extra"))
        probe.startWith(cvsMapping(top))

        probe.change(cvsMapping(top) + cvsMapping(extra))

        assertEquals(listOf(listOf(extra)), probe.walks)
        assertEquals(setOf(extra), probe.dirty.toSet())
    }

    // Review focus: mappings that change while a walk runs drop its result; the new mappings are planned against the
    // stored result, not against the dropped one.
    @Test
    @DisplayName("Mappings changed during a walk are planned against the stored result")
    fun mappingsChangedDuringAWalkArePlannedAgainstTheStoredResult() {
        val top = workingCopy(projectDir().resolve("top"))
        val extra = workingCopy(projectDir().resolve("extra"))
        val more = workingCopy(projectDir().resolve("more"))
        probe.startWith(cvsMapping(top))
        var changed = false
        probe.onVisit = { _ ->
            if (!changed) {
                changed = true
                val latest = cvsMapping(top) + cvsMapping(extra) + cvsMapping(more)
                val application = ApplicationManager.getApplication()
                if (application.isDispatchThread) ProjectLevelVcsManager.getInstance(project()).directoryMappings = latest
                else application.invokeAndWait({ ProjectLevelVcsManager.getInstance(project()).directoryMappings = latest },
                                               ModalityState.any())
            }
        }

        probe.change(cvsMapping(top) + cvsMapping(extra))

        assertEquals(listOf(listOf(extra), listOf(extra, more)), probe.walks)
        assertEquals(setOf(top, extra, more), probe.publishedRoots())
        assertEquals(setOf(top, extra, more), checkNotNull(storedResult()).roots.map(::real).toSet())
    }

    // ---------------------------------------------------------------------------------------------------------------

    private fun projectDir(): Path {
        module.get()
        return real(projectPath.get())
    }

    private fun workingCopy(dir: Path, root: String = repository): Path =
        real(FakeWorkingCopy.write(dir.createDirectories(), root, "module/${dir.fileName}"))

    private fun deleteAdminFiles(dir: Path) {
        Files.walk(dir.resolve("CVS")).use { paths -> paths.sorted(Comparator.reverseOrder()).forEach(Files::delete) }
    }

    private fun project(): Project = project.get()

    private fun state(): CvsRootDiscoveryState = project().getService(CvsRootDiscoveryState::class.java)

    private fun storedResult(): CvsRootDiscoveryState.Result? = state().result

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

    private fun mappingDirectories(mappings: List<VcsDirectoryMapping>): Set<String> =
        mappings.map { if (it.isDefaultMapping) "" else real(Path.of(it.directory)).toString() }.toSet()

    private companion object {
        /** [path] with backslashes and the drive letter in the other case (Windows), or unchanged elsewhere. */
        fun otherSpelling(path: String): String {
            val back = path.replace('/', '\\')
            if (back.length < 2 || back[1] != ':') return path
            val drive = back[0]
            return (if (drive.isUpperCase()) drive.lowercaseChar() else drive.uppercaseChar()) + back.substring(1)
        }
    }
}
