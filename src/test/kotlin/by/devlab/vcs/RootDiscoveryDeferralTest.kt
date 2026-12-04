package by.devlab.vcs

import by.devlab.cvs.CvsTestSession
import by.devlab.cvs.TestData
import by.devlab.cvs.branches.BranchFixtures
import by.devlab.cvs.branches.BranchListService
import by.devlab.cvs.branches.BranchOperations
import by.devlab.cvs.branches.BranchReport
import by.devlab.cvs.branches.BranchSwitcher
import by.devlab.cvs.branches.SwitchTarget
import by.devlab.cvs.branches.TestPrompts
import by.devlab.vcs.DiscoveryProbe.Companion.cvsMapping
import by.devlab.vcs.DiscoveryProbe.Companion.real
import com.intellij.cvsSupport2.cvsExecution.CvsOperationActivity
import com.intellij.cvsSupport2.cvsExecution.CvsOperationExecutor
import com.intellij.cvsSupport2.cvsExecution.CvsOperationExecutorCallback
import com.intellij.cvsSupport2.cvsExecution.ModalityContext
import com.intellij.cvsSupport2.cvshandlers.CvsHandler
import com.intellij.cvsSupport2.cvshandlers.FileSetToBeUpdated
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.progress.ProcessCanceledException
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.vcs.ProjectLevelVcsManager
import com.intellij.openapi.vcs.VcsDirectoryMapping
import com.intellij.testFramework.LoggedErrorProcessor
import com.intellij.testFramework.junit5.TestApplication
import com.intellij.testFramework.junit5.fixture.moduleFixture
import com.intellij.testFramework.junit5.fixture.projectFixture
import com.intellij.testFramework.junit5.fixture.tempPathFixture
import com.intellij.util.concurrency.AppExecutorUtil
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.RegisterExtension
import java.nio.file.Path
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutionException
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.io.path.createDirectories

/**
 * Requirement "Discovery waits for running CVS operations" of capability working-copy-detection: the plugin's CVS root
 * discovery while CVS commands run through `CvsOperationExecutor.performActionSync`, the path every CVS command of the
 * plugin takes. The commands are fake handlers that block until released, run on each execution path of the executor
 * (inline, background task, synchronous progress; design decision 20), and a branch switch on the throwaway test server.
 */
@TestApplication
class RootDiscoveryDeferralTest {

    companion object {
        @JvmField
        @RegisterExtension
        val session = CvsTestSession()
    }

    private val projectPath = tempPathFixture()
    private val project = projectFixture(projectPath, openAfterCreation = true)
    private val module = project.moduleFixture(projectPath, addPathToSourceRoot = true)
    private val disposable = Disposer.newDisposable()
    private val probe = DiscoveryProbe({ project.get() }, disposable)

    private val repository = ":pserver:anonymous@cvs.example.invalid:/cvsroot"

    @AfterEach
    fun tearDown() {
        Disposer.dispose(disposable)
    }

    @Test
    @DisplayName("Mapping changes during a command are handled once after it")
    fun mappingChangesDuringACommandAreHandledOnceAfterIt() {
        val top = workingCopy("top")
        val extra = workingCopy("extra")
        val more = workingCopy("more")
        probe.startWith(cvsMapping(top))

        val command = Command()
        val running = command.start()
        probe.setMappings(cvsMapping(top) + cvsMapping(extra))
        probe.setMappings(cvsMapping(top) + cvsMapping(extra) + cvsMapping(more))
        repeat(10) { probe.pump() }
        assertEquals(emptyList<Boolean>(), probe.starts)

        command.release()
        running.get(30, TimeUnit.SECONDS)
        probe.awaitCompletion()

        assertEquals(listOf(false), probe.starts)
        assertEquals(setOf(top, extra, more), probe.publishedRoots())
    }

    @Test
    @DisplayName("Start-up check waits for a running command")
    fun startUpCheckWaitsForARunningCommand() {
        val top = workingCopy("top")
        probe.startWith(cvsMapping(top))
        probe.deactivate()

        val command = Command()
        val running = command.start()
        probe.activate()
        repeat(10) { probe.pump() }
        assertEquals(emptyList<Boolean>(), probe.starts)

        command.release()
        running.get(30, TimeUnit.SECONDS)
        probe.awaitCompletion()

        assertEquals(listOf(false), probe.starts)
        assertEquals(setOf(top), probe.publishedRoots())
    }

    @Test
    @DisplayName("A canceled command releases discovery")
    fun aCanceledCommandReleasesDiscovery() = assertWaitingDiscoveryRunsAfter(Outcome.CANCEL)

    // Review focus: a command that throws, on each execution path, ends exactly once and releases discovery.
    @Test
    @DisplayName("A canceled command releases discovery (command throws)")
    fun aCanceledCommandReleasesDiscoveryCommandThrows() = assertWaitingDiscoveryRunsAfter(Outcome.THROW)

    /**
     * On each execution path: a command that ends with [outcome] holds a discovery requested while it runs, and the
     * discovery runs once it has ended. The mappings change as the command begins: the synchronous path holds the UI
     * thread in a modal progress while the command runs, so no UI event can run then.
     */
    private fun assertWaitingDiscoveryRunsAfter(outcome: Outcome) {
        for (path in CvsOperationExecutor.ExecutionPath.entries) {
            val top = workingCopy("top-$path")
            val extra = workingCopy("extra-$path")
            probe.startWith(cvsMapping(top))
            val changed = changeMappingsWhenACommandBegins(cvsMapping(top) + cvsMapping(extra))

            val command = Command(path, outcome)
            val running = command.start()
            if (path != CvsOperationExecutor.ExecutionPath.SYNCHRONOUS) repeat(5) { probe.pump() }
            assertEquals(emptyList<Boolean>(), probe.starts, "$path")

            LoggedErrorProcessor.executeWith<Throwable>(object : LoggedErrorProcessor() {
                override fun processError(category: String, message: String, details: Array<out String>, t: Throwable?) =
                    if (t is CommandFailure) emptySet() else super.processError(category, message, details, t)
            }) {
                command.release()
                awaitEnd(running)
                probe.awaitCompletion()
            }

            assertEquals(true, changed.get(), "$path")
            assertEquals(listOf(false), probe.starts, "$path")
            assertEquals(setOf(top, extra), probe.publishedRoots(), "$path")
            assertFalse(activity().isBusy, "$path")
        }
    }

    // Review focus: a command that runs another command inside it holds discovery until the outer one ends.
    @Test
    @DisplayName("Mapping changes during a command are handled once after it (nested command)")
    fun mappingChangesDuringACommandAreHandledOnceAfterItNestedCommand() {
        val top = workingCopy("top")
        val extra = workingCopy("extra")
        probe.startWith(cvsMapping(top))

        val inner = CountDownLatch(1)
        val command = Command(nested = { Command().also { it.release() }.perform(); inner.countDown() })
        val running = command.start()
        probe.setMappings(cvsMapping(top) + cvsMapping(extra))
        command.releaseInnerOnly()
        check(inner.await(30, TimeUnit.SECONDS)) { "the nested command did not end" }
        repeat(10) { probe.pump() }
        assertEquals(emptyList<Boolean>(), probe.starts)

        command.release()
        running.get(30, TimeUnit.SECONDS)
        probe.awaitCompletion()

        assertEquals(listOf(false), probe.starts)
        assertFalse(activity().isBusy)
    }

    @Test
    @DisplayName("A branch switch holds discovery")
    fun aBranchSwitchHoldsDiscovery() {
        val parent = session.newDirectory("switch-wc")
        val seed = session.newDirectory("switch-seed")
        TestData.write(seed.resolve("one.txt"), "one\n".toByteArray())
        session.importModule("alice", seed, "switch")
        session.branch("switch", "BR_SWITCH")
        val first = real(session.checkout("alice", "switch", parent))
        val second = real(session.checkout("alice", "switch", session.newDirectory("switch-wc2")))
        val extra = real(FakeWorkingCopy.write(projectDir().resolve("extra").createDirectories(), repository))
        probe.startWith(cvsMapping(first) + cvsMapping(second))
        BranchFixtures.refreshed(project.get())
        for (root in listOf(first, second)) {
            BranchListService.getInstance(project.get()).set(root, listOf("BR_SWITCH"), System.currentTimeMillis())
        }
        val changed = changeMappingsWhenACommandBegins(cvsMapping(first) + cvsMapping(second) + cvsMapping(extra))
        val switched = AtomicBoolean()
        val startedAfterTheSwitch = Collections.synchronizedList(ArrayList<Boolean>())
        probe.onStart = { startedAfterTheSwitch.add(switched.get()) }

        var report: BranchReport? = null
        val queued = BranchOperations.getInstance(project.get()).queueIfIdle("Switching to BR_SWITCH") {
            report = BranchSwitcher(project.get(), TestPrompts()).switch(SwitchTarget.Branch("BR_SWITCH"), listOf(first, second))
            switched.set(true)
        }
        probe.awaitCompletion()

        assertEquals(true, queued)
        assertEquals(2, report!!.switched.size)
        assertEquals(true, changed.get())
        assertEquals(listOf(true), startedAfterTheSwitch)
        assertEquals(listOf(false), probe.starts)
        assertEquals(setOf(first, second, extra), probe.publishedRoots())
    }

    // ---------------------------------------------------------------------------------------------------------------

    private enum class Outcome { SUCCEED, CANCEL, THROW }

    private class CommandFailure : RuntimeException("the test command failed")

    /**
     * A CVS command of the project whose handler blocks until [release]; run with [path] forced, it then succeeds, is
     * canceled by the user (its progress canceled) or throws, as [outcome] says. [nested] runs inside it before it blocks
     * on the outer latch.
     */
    private inner class Command(
        private val path: CvsOperationExecutor.ExecutionPath = CvsOperationExecutor.ExecutionPath.INLINE,
        private val outcome: Outcome = Outcome.SUCCEED,
        private val nested: (() -> Unit)? = null,
    ) {
        private val entered = CountDownLatch(1)
        private val innerGate = CountDownLatch(1)
        private val gate = CountDownLatch(1)

        fun release() {
            innerGate.countDown()
            gate.countDown()
        }

        fun releaseInnerOnly() = innerGate.countDown()

        /** Runs the command on a pooled thread and returns once its handler runs. */
        fun start(): Future<*> {
            val future = AppExecutorUtil.getAppExecutorService().submit { perform() }
            check(entered.await(30, TimeUnit.SECONDS)) { "the test command did not start" }
            return future
        }

        fun perform() {
            val executor = CvsOperationExecutor(true, project.get(), ModalityState.nonModal())
            executor.setShowErrors(false)
            executor.setIsQuietOperation(true)
            CvsOperationExecutor.forcePathForTests(path, disposable)
            executor.performActionSync(Handler(), CvsOperationExecutorCallback.EMPTY)
        }

        private inner class Handler : CvsHandler("Test command", FileSetToBeUpdated.EMPTY) {
            private var canceled = false

            override fun getFilesToProcessCount(): Int = 0

            override fun login(project: Project?): Boolean = true

            override fun isCanceled(): Boolean = canceled

            override fun internalRun(project: Project?, executor: ModalityContext?, runInReadAction: Boolean) {
                entered.countDown()
                if (nested != null) {
                    check(innerGate.await(30, TimeUnit.SECONDS))
                    nested.invoke()
                }
                check(gate.await(30, TimeUnit.SECONDS)) { "the test command was not released" }
                when (outcome) {
                    Outcome.SUCCEED -> Unit
                    Outcome.CANCEL -> {
                        ProgressManager.getInstance().progressIndicator?.cancel()
                        canceled = true
                        throw ProcessCanceledException()
                    }
                    Outcome.THROW -> throw CommandFailure()
                }
            }
        }
    }

    /**
     * Replaces the mappings with [mappings] on the thread of the next CVS command of the project, as it begins; the
     * returned flag tells whether that happened.
     */
    private fun changeMappingsWhenACommandBegins(mappings: List<VcsDirectoryMapping>): AtomicBoolean {
        val changed = AtomicBoolean()
        activity().setBeginListenerForTests({
            if (changed.compareAndSet(false, true)) {
                ApplicationManager.getApplication().invokeAndWait(
                    { ProjectLevelVcsManager.getInstance(project.get()).directoryMappings = mappings }, ModalityState.any())
            }
        }, disposable)
        return changed
    }

    /** Waits for the command thread to end; a command that failed on purpose ends with its failure. */
    private fun awaitEnd(running: Future<*>) {
        try {
            running.get(30, TimeUnit.SECONDS)
        } catch (e: ExecutionException) {
            if (e.cause !is CommandFailure && e.cause !is ProcessCanceledException) throw e
        }
    }

    private fun activity(): CvsOperationActivity = CvsOperationActivity.getInstance(project.get())

    private fun projectDir(): Path {
        module.get()
        return real(projectPath.get())
    }

    private fun workingCopy(name: String): Path =
        real(FakeWorkingCopy.write(projectDir().resolve(name).createDirectories(), repository, "module/$name"))
}
