package by.devlab.vcs

import by.devlab.vcs.DiscoveryProbe.Companion.cvsMapping
import by.devlab.vcs.DiscoveryProbe.Companion.defaultMapping
import by.devlab.vcs.DiscoveryProbe.Companion.real
import by.devlab.vcs.DiscoveryProbe.Companion.vfsPath
import com.intellij.CvsBundle
import com.intellij.cvsSupport2.cvsExecution.CvsOperationActivity
import com.intellij.cvsSupport2.cvsoperations.common.CvsRootDiscovery
import com.intellij.cvsSupport2.cvsoperations.common.CvsRootDiscoveryState
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.application.WriteAction
import com.intellij.openapi.module.ModuleManager
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.progress.util.ProgressIndicatorBase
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
import java.util.Collections
import java.util.logging.Handler
import java.util.logging.Level
import java.util.logging.LogRecord
import kotlin.io.path.createDirectories

/**
 * Requirements "Discovery reuses its last result at start", "Mapping changes are handled within their subtree",
 * "Discovery marks only new roots dirty" and "Failed discovery is retried a bounded number of times" of capability
 * working-copy-detection, through the plugin's own CVS root discovery as CVS activation runs it in a test project.
 *
 * Layout: the project directory is the content root of the project's only module; working copies are fake (admin
 * files only, [FakeWorkingCopy]). "At project start" is a deactivation and activation of the CVS VCS, which is what
 * opening the project runs; the stored result lives in the project's [CvsRootDiscoveryState].
 * Retry delays and unreadable directories are injected through the discovery's test hooks (design decision 18).
 */
@TestApplication
class RootDiscoveryTest {

    private val projectPath = tempPathFixture()
    private val otherPath = tempPathFixture()
    private val project = projectFixture(projectPath, openAfterCreation = true)
    private val module = project.moduleFixture(projectPath, addPathToSourceRoot = true)
    private val disposable = Disposer.newDisposable()
    private val probe = DiscoveryProbe({ project.get() }, disposable)
    private val retries: MutableList<Pair<Runnable, Long>> = Collections.synchronizedList(ArrayList())
    private val unreadable: MutableSet<Path> = Collections.synchronizedSet(HashSet())
    private val warnings: MutableList<String> = Collections.synchronizedList(ArrayList())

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
    @DisplayName("Unchanged project starts without a walk (backslashes and drive-letter case)")
    fun unchangedProjectStartsWithoutAWalkBackslashesAndDriveLetterCase() {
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
        repeat(10) { probe.pump() }
        val marked = probe.dirty.toList()
        addModule(projectDir().resolve("synced").createDirectories())
        repeat(10) { probe.pump() }

        assertEquals(listOf(listOf(extra)), probe.walks)
        assertEquals(setOf(extra), marked.toSet())
        // A later content-root change (a project sync) does not mark the roots dirty again.
        assertEquals(marked, probe.dirty.toList())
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

    @Test
    @DisplayName("Failed walk is retried after the delays")
    fun failedWalkIsRetriedAfterTheDelays() {
        val (top, extra) = topAndBrokenExtra()

        probe.setMappings(cvsMapping(top) + cvsMapping(extra))
        failAllAttempts()

        assertEquals(listOf(10_000L, 60_000L, 300_000L), retries.map { it.second })
        assertEquals(4, probe.walks.size)
        assertEquals(setOf(top.toString(), extra.toString()), mappingDirectories(probe.currentMappings()))
        assertEquals(emptyList<List<Path>>(), probe.completions)
    }

    @Test
    @DisplayName("Walk that failed during a command is retried after it")
    fun walkThatFailedDuringACommandIsRetriedAfterIt() {
        val (top, extra) = topAndBrokenExtra()
        var command: CvsOperationActivity.Handle? = null
        probe.onVisit = { if (command == null) command = CvsOperationActivity.getInstance(project()).begin() }

        probe.setMappings(cvsMapping(top) + cvsMapping(extra))
        probe.awaitUntil("the first walk") { probe.walks.size == 1 && probe.ends.isNotEmpty() }
        repeat(5) { probe.pump() }
        assertEquals(1, probe.walks.size)
        unreadable.clear()
        command!!.end()
        probe.awaitCompletion()

        assertEquals(emptyList<Pair<Runnable, Long>>(), retries)
        assertEquals(2, probe.walks.size)
        assertEquals(setOf(top, extra, real(extra.resolve("lib"))), probe.publishedRoots())
    }

    @Test
    @DisplayName("Retry that succeeds publishes the result")
    fun retryThatSucceedsPublishesTheResult() {
        val (top, extra) = topAndBrokenExtra()
        probe.setMappings(cvsMapping(top) + cvsMapping(extra))
        awaitRetries(1)

        unreadable.clear()
        runRetry(0)
        probe.awaitCompletion()

        val lib = real(extra.resolve("lib"))
        assertEquals(setOf(top, extra, lib), probe.publishedRoots())
        assertEquals(setOf(top, extra, lib), checkNotNull(storedResult()).roots.map(::real).toSet())
    }

    @Test
    @DisplayName("Exhausted retries log the failing paths")
    fun exhaustedRetriesLogTheFailingPaths() {
        val (top, extra) = topAndBrokenExtra()
        probe.setMappings(cvsMapping(top) + cvsMapping(extra))
        failAllAttempts()

        val broken = extra.resolve("broken")
        assertEquals(1, warnings.count { it.contains(broken.toString()) }, "$warnings")
        mappingsChangedEvent()
        assertEquals(4, probe.walks.size)
        assertEquals(3, retries.size)
    }

    @Test
    @DisplayName("Canceled walk is not retried")
    fun canceledWalkIsNotRetried() {
        val (top, extra) = topAndBrokenExtra()
        unreadable.clear()
        probe.onVisit = { ProgressManager.getInstance().progressIndicator?.cancel() }

        probe.setMappings(cvsMapping(top) + cvsMapping(extra))
        probe.awaitUntil("the canceled walk to end") { probe.ends.isNotEmpty() }
        mappingsChangedEvent()

        assertEquals(1, probe.starts.size)
        assertEquals(emptyList<Pair<Runnable, Long>>(), retries)
        assertEquals(emptyList<List<Path>>(), probe.completions)
    }

    // Review focus: a retry timer that fires after the mappings changed or after deactivation is dropped, and does not
    // count as an attempt of the new mappings.
    @Test
    @DisplayName("A retry timer for older mappings or after deactivation is dropped")
    fun aRetryTimerForOlderMappingsOrAfterDeactivationIsDropped() {
        val (top, extra) = topAndBrokenExtra()
        val other = workingCopy(projectDir().resolve("other"))
        unreadable.add(real(other.resolve("broken").createDirectories()))
        probe.setMappings(cvsMapping(top) + cvsMapping(extra))
        awaitRetries(1)
        probe.setMappings(cvsMapping(top) + cvsMapping(other))
        awaitRetries(2)

        runRetry(0)
        repeat(5) { probe.pump() }
        probe.deactivate()
        runRetry(1)
        repeat(5) { probe.pump() }

        assertEquals(listOf(10_000L, 10_000L), retries.map { it.second })
        assertEquals(2, probe.walks.size)
    }

    /** Requirement "Discovery updates its progress text at a bounded rate", on the walk's progress callback. */
    @Test
    @DisplayName("Rapid directories are throttled")
    fun rapidDirectoriesAreThrottled() {
        val indicator = TextRecordingIndicator()
        var now = 0L
        val visited = mutableListOf<Path>()
        val progress = CvsRootDiscovery.WalkProgress(indicator, { visited.add(it) }) { now }

        for (i in 1..100) {
            progress.onDirectory(Path.of("dir$i"), i, 0)
            now += 1_000_000 // 1 ms
        }
        now = 150_000_000
        progress.onDirectory(Path.of("late"), 101, 1)

        assertEquals(listOf("dir1", "late"), indicator.texts2)
        assertEquals(2, indicator.texts.size)
        assertEquals(101, visited.size)
    }

    @Test
    @DisplayName("The last directory is shown when the walk ends")
    fun theLastDirectoryIsShownWhenTheWalkEnds() {
        val indicator = TextRecordingIndicator()
        var now = 0L
        val progress = CvsRootDiscovery.WalkProgress(indicator, {}) { now }

        progress.onDirectory(Path.of("a"), 1, 0)
        now += 10_000_000
        progress.onDirectory(Path.of("b"), 2, 0)
        progress.onDirectory(Path.of("c"), 3, 1)
        progress.flush()

        assertEquals(listOf("a", "c"), indicator.texts2)
        assertEquals(CvsBundle.message("progress.text.discovering.cvs.roots", 3, 1), indicator.texts.last())
    }

    private class TextRecordingIndicator : ProgressIndicatorBase() {
        val texts = mutableListOf<String>()
        val texts2 = mutableListOf<String>()

        override fun setText(text: String?) {
            texts += text.orEmpty()
            super.setText(text)
        }

        override fun setText2(text: String?) {
            texts2 += text.orEmpty()
            super.setText2(text)
        }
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

    /**
     * A mapped working copy `top` and a working copy `extra` holding the nested working copy `lib` of another
     * repository and a directory `broken` that the walk cannot read; discovery of `top` has completed, with the retry
     * delays and the unreadable paths injected ([retries], [unreadable]) and its warnings recorded ([warnings]).
     */
    private fun topAndBrokenExtra(): Pair<Path, Path> {
        val top = workingCopy(projectDir().resolve("top"))
        val extra = workingCopy(projectDir().resolve("extra"))
        FakeWorkingCopy.track(extra, workingCopy(extra.resolve("lib"), otherRepository))
        unreadable.add(real(extra.resolve("broken").createDirectories()))
        probe.startWith(cvsMapping(top))
        probe.discovery().setRetrySchedulerForTests({ task, delay -> retries.add(task to delay) }, disposable)
        probe.discovery().setUnreadableForTests({ path -> runCatching { real(path) }.getOrNull() in unreadable }, disposable)
        val logger = java.util.logging.Logger.getLogger("#" + CvsRootDiscovery::class.java.name)
        val handler = object : Handler() {
            override fun publish(record: LogRecord) {
                if (record.level == Level.WARNING) warnings.add(record.message)
            }

            override fun flush() {}

            override fun close() {}
        }
        logger.addHandler(handler)
        Disposer.register(disposable) { logger.removeHandler(handler) }
        return top to extra
    }

    /** Lets the first walk and its 3 retries fail, then waits for the warning that ends them. */
    private fun failAllAttempts() {
        for (attempt in 1..3) {
            awaitRetries(attempt)
            runRetry(attempt - 1)
        }
        probe.awaitUntil("the warning after the last retry") { warnings.isNotEmpty() }
        repeat(5) { probe.pump() }
    }

    private fun awaitRetries(count: Int) = probe.awaitUntil("$count scheduled retries") { retries.size >= count }

    /** Fires the scheduled retry number [index] as its timer would, then runs the UI events it posts. */
    private fun runRetry(index: Int) {
        retries[index].first.run()
        probe.pump()
    }

    /** Tells the project its VCS mappings changed without changing them, as the platform does after a refresh. */
    private fun mappingsChangedEvent() {
        runInEdtAndWait {
            project().messageBus.syncPublisher(ProjectLevelVcsManager.VCS_CONFIGURATION_CHANGED).directoryMappingChanged()
        }
        repeat(10) { probe.pump() }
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
