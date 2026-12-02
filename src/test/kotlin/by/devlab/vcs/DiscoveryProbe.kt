package by.devlab.vcs

import com.intellij.cvsSupport2.CvsVcs2
import com.intellij.cvsSupport2.cvsExecution.CvsOperationActivity
import com.intellij.cvsSupport2.cvsoperations.common.CvsRootDiscovery
import com.intellij.openapi.Disposable
import com.intellij.openapi.project.Project
import com.intellij.openapi.vcs.ProjectLevelVcsManager
import com.intellij.openapi.vcs.VcsDirectoryMapping
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.runInEdtAndWait
import java.nio.file.Path
import java.util.Collections

/**
 * Drives the plugin's CVS root discovery in a test project and records what it reports through its test listener
 * (design decision 18): walks, dirty marks, starts and completions, with paths as real paths.
 */
class DiscoveryProbe(private val project: () -> Project, private val parent: Disposable) : CvsRootDiscovery.TestListener {
    val walks: MutableList<List<Path>> = Collections.synchronizedList(ArrayList())
    val dirty: MutableList<Path> = Collections.synchronizedList(ArrayList())
    val completions: MutableList<List<Path>> = Collections.synchronizedList(ArrayList())

    /** For each discovery started, whether a CVS command of the project was running at that moment. */
    val starts: MutableList<Boolean> = Collections.synchronizedList(ArrayList())

    /** One entry for each discovery run that ended, whether it completed, failed or was canceled. */
    val ends: MutableList<Unit> = Collections.synchronizedList(ArrayList())

    /** Called on each directory a walk is about to read. */
    @Volatile var onVisit: (Path) -> Unit = {}

    override fun visiting(directory: Path) = onVisit(directory)

    /** Called when a walk starts. */
    @Volatile var onStart: () -> Unit = {}

    override fun started() {
        onStart()
        starts.add(CvsOperationActivity.getInstance(project()).isBusy)
    }

    override fun walked(containers: List<Path>, directories: Int) {
        walks.add(containers.map(::real))
    }

    override fun markedDirty(roots: List<Path>) {
        dirty.addAll(roots.map(::real))
    }

    override fun ended() {
        ends.add(Unit)
    }

    override fun completed(roots: List<Path>) {
        completions.add(roots.map(::real))
    }

    fun clear() {
        walks.clear()
        dirty.clear()
        completions.clear()
        starts.clear()
        ends.clear()
    }

    fun discovery(): CvsRootDiscovery = CvsVcs2.getInstance(project()).rootDiscoveryForTests

    fun currentMappings(): List<VcsDirectoryMapping> =
        ProjectLevelVcsManager.getInstance(project()).directoryMappings.toList()

    fun setMappings(mappings: List<VcsDirectoryMapping>) {
        runInEdtAndWait { ProjectLevelVcsManager.getInstance(project()).directoryMappings = mappings }
    }

    /**
     * Maps the project with [mappings], which activates CVS, and waits for the first discovery to complete; then
     * forgets what it reported unless [keepEvents].
     */
    fun startWith(mappings: List<VcsDirectoryMapping>, keepEvents: Boolean = false) {
        discovery().setTestListenerForTests(this, parent)
        clear()
        setMappings(mappings)
        awaitCompletion()
        if (!keepEvents) clear()
    }

    /** Replaces the mappings with [mappings] and waits for the discovery they start to complete; [completions] then holds only its own. */
    fun change(mappings: List<VcsDirectoryMapping>) {
        completions.clear()
        setMappings(mappings)
        awaitCompletion()
    }

    /**
     * Deactivates the root discovery as `CvsVcs2.deactivate` does when the project is closed. (The discovery is driven
     * directly: the CVS deletion listener that `CvsVcs2.activate` also starts cannot be started a second time in one
     * session.)
     */
    fun deactivate() = runInEdtAndWait {
        discovery().deactivate()
        PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()
    }

    /** Activates the root discovery as `CvsVcs2.activate` does when the project is opened. */
    fun activate() = runInEdtAndWait { discovery().activate() }

    /** [deactivate], [whileClosed], [activate], then waits for the discovery of the start to complete. */
    fun restart(whileClosed: () -> Unit = {}) {
        deactivate()
        whileClosed()
        activate()
        awaitCompletion()
    }

    /** Waits until a discovery has completed, then lets the mapping events of its publication arrive. */
    fun awaitCompletion() {
        awaitUntil("a CVS root discovery to complete") { completions.isNotEmpty() }
        repeat(5) { pump() }
    }

    /** Runs UI events until [condition] holds; fails after 30 s waiting for [what]. */
    fun awaitUntil(what: String, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 30_000
        while (!condition()) {
            check(System.currentTimeMillis() < deadline) { "waited 30 s for $what" }
            pump()
        }
    }

    /** Runs the pending UI events, then waits briefly. */
    fun pump() {
        runInEdtAndWait { PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue() }
        Thread.sleep(20)
    }

    fun publishedRoots(): Set<Path> = completions.last().toSet()

    companion object {
        fun real(path: Path): Path = path.toRealPath()

        fun real(path: String): Path = Path.of(path).toRealPath()

        fun defaultMapping() = listOf(VcsDirectoryMapping("", "CVS"))

        fun cvsMapping(dir: Path) = listOf(VcsDirectoryMapping(vfsPath(dir), "CVS"))

        fun vfsPath(dir: Path): String =
            checkNotNull(LocalFileSystem.getInstance().refreshAndFindFileByNioFile(dir)) { "no VFS file for $dir" }.path
    }
}
