package by.devlab.cvs.branches

import com.intellij.cvsSupport2.CvsVcs2
import com.intellij.cvsSupport2.cvsExecution.CvsOperationActivity
import com.intellij.openapi.Disposable
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.fileEditor.FileEditorManagerEvent
import com.intellij.openapi.fileEditor.FileEditorManagerListener
import com.intellij.openapi.wm.impl.status.widget.StatusBarWidgetsManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.vcs.ProjectLevelVcsManager
import com.intellij.openapi.vcs.VcsListener
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.openapi.vfs.VirtualFileManager
import com.intellij.openapi.vfs.newvfs.BulkFileListener
import com.intellij.openapi.vfs.newvfs.events.VFileContentChangeEvent
import com.intellij.openapi.vfs.newvfs.events.VFileDeleteEvent
import com.intellij.openapi.vfs.newvfs.events.VFileEvent
import com.intellij.openapi.vfs.newvfs.events.VFileMoveEvent
import com.intellij.util.concurrency.AppExecutorUtil
import com.intellij.util.messages.Topic
import java.io.IOException
import java.nio.file.Files
import java.nio.file.InvalidPathException
import java.nio.file.LinkOption
import java.nio.file.Path
import java.util.concurrent.ExecutionException
import java.util.concurrent.Future
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicInteger

/** Told when the cached branch state of a project's CVS roots changed. */
fun interface BranchStateListener {
    fun stateChanged()
}

/**
 * The branch state of every CVS working-copy root of a project, cached and refreshed in the background (design
 * decisions 5, 8, 11, 16, 17, 19). The widgets and the commit window only read it.
 */
@Service(Service.Level.PROJECT)
class BranchStateService(private val project: Project) : Disposable {

    /** One working-copy root: its directory, the name shown for it (the directory's name) and its status. */
    data class Root(val path: Path, val name: String, val status: RootStatus)

    /** What the indicator shows: [text], [tooltip] (lines separated by `\n`) and the [state] of the shown root. */
    data class Indicator(val text: String, val tooltip: String, val state: BranchState)

    /**
     * The root states are recomputed one after another on [stateExecutor]; the mixed scans run on [scanExecutor], so
     * that a state never waits for a scan (design decision 7).
     */
    private val stateExecutor = AppExecutorUtil.createBoundedScheduledExecutorService("CVS branch state", 1)
    private val scanExecutor = AppExecutorUtil.createBoundedScheduledExecutorService("CVS branch mixed scan", 1)

    private val lock = Any()

    /** State work requested since the last state recomputation started; guarded by [lock]. */
    private var rediscoverRequested = false
    private var scanAllRequested = false
    private val changedPaths = LinkedHashSet<Path>()
    private var scheduled: Future<*>? = null

    /** The last state recomputation submitted to [stateExecutor]; guarded by [lock]. */
    private var last: Future<*>? = null

    /**
     * What a root's next scan must do: read the whole working copy again ([full]) or the [dirty] directories, on top
     * of what its model has not finished (design decision 11).
     */
    private class ScanRequest(var full: Boolean = false, val dirty: MutableSet<Path> = LinkedHashSet()) {
        fun merge(other: ScanRequest) {
            full = full || other.full
            dirty.addAll(other.dirty)
        }
    }

    /** Roots to scan since the last scan started, the pending scan and the last one submitted; guarded by [lock]. */
    private val scanRequested = LinkedHashMap<Path, ScanRequest>()
    private var scanScheduled: Future<*>? = null
    private var lastScan: Future<*>? = null

    /** The roots the running scan took and has not finished; guarded by [lock]. */
    private val scanning = LinkedHashSet<Path>()

    /** Whether a state recomputation runs now; guarded by [lock]. */
    private var recomputing = false

    /** The roots whose last scan failed, so that their cached count is not current; guarded by [lock]. */
    private val unscanned = HashSet<Path>()

    /** Serializes the updates of [cache] from the two executors. */
    private val cacheLock = Any()

    @Volatile
    private var cache: List<Root> = emptyList()

    /** The mixed model of each scanned root (design decision 9). Used on [scanExecutor] only. */
    private val models = HashMap<Path, MixedModel>()

    /** The root directories found at the last discovery, or null before the first one. Used on [stateExecutor] only. */
    private var rootPaths: List<Path>? = null

    /** The directories mapped to CVS at the last discovery; only events below them can change the roots. */
    @Volatile
    private var mappedDirs: List<Path> = emptyList()

    @Volatile
    private var disposed = false

    /** Test hook: called with each directory the mixed scan reaches, before it is read. */
    @Volatile
    internal var onScanDirectory: (Path) -> Unit = {}

    /** Test hook: how many times the roots were looked for. */
    internal val discoveries = AtomicInteger()

    /** Test hook: how many times [mixedFiles] walked a root itself instead of using a scan's count. */
    internal val directCounts = AtomicInteger()

    init {
        val connection = project.messageBus.connect(this)
        connection.subscribe(VirtualFileManager.VFS_CHANGES, object : BulkFileListener {
            override fun after(events: List<VFileEvent>) = onFileEvents(events)
        })
        // A mapping change finds the roots again; only new roots and roots whose state changed are scanned again.
        connection.subscribe(ProjectLevelVcsManager.VCS_CONFIGURATION_CHANGED, VcsListener {
            request(rediscover = true, scanAll = false, paths = emptyList())
        })
        // With several roots the shown root follows the active editor (design decision 8).
        connection.subscribe(FileEditorManagerListener.FILE_EDITOR_MANAGER, object : FileEditorManagerListener {
            override fun selectionChanged(event: FileEditorManagerEvent) {
                if (cache.size > 1) project.messageBus.syncPublisher(TOPIC).stateChanged()
            }
        })
        // No mixed scan runs during a CVS command, which rewrites the admin files a scan reads; the roots requested
        // meanwhile are scanned in one pass after the last command ends.
        commands.addIdleListener({ resumeScans() }, this)
        refresh()
    }

    /** The project's running CVS commands, branch operations included. */
    private val commands: CvsOperationActivity get() = CvsOperationActivity.getInstance(project)

    /** Schedules the scan held back by a CVS command, if roots wait for it. */
    private fun resumeScans() {
        synchronized(lock) {
            requestScan(emptyMap())
        }
    }

    /**
     * Turns VFS events into recomputations (design decision 11): a changed `CVS/Tag`, `CVS/Entries` or
     * `CVS/Entries.Log` recomputes the root that holds it; a `CVS` directory or its `Root` or `Repository` file
     * created, deleted or moved inside the CVS mappings finds the roots again. Runs on the thread that applies the
     * events, so it only looks at the paths.
     */
    private fun onFileEvents(events: List<VFileEvent>) {
        if (disposed) return
        var rediscover = false
        val changed = ArrayList<Path>()
        val mapped = mappedDirs
        for (event in events) {
            val paths = if (event is VFileMoveEvent) listOf(event.oldPath, event.path) else listOf(event.path)
            for (eventPath in paths) {
                val name = eventPath.substringAfterLast('/')
                val parentName = eventPath.substringBeforeLast('/', "").substringAfterLast('/')
                when {
                    name == "CVS" && event !is VFileContentChangeEvent -> {
                        // The VFS reports every file system the IDE sees; only the project's mappings matter.
                        val dir = pathOf(eventPath.substringBeforeLast('/', ""))
                        if (dir != null && mapped.any { dir.startsWith(it) }) {
                            rediscover = true
                            changed.add(dir)
                        }
                    }
                    parentName == "CVS" && name in STATE_FILES -> {
                        pathOf(eventPath.substringBeforeLast('/').substringBeforeLast('/', ""))?.let { changed.add(it) }
                    }
                    parentName == "CVS" && name in ROOT_FILES && event !is VFileContentChangeEvent -> {
                        val dir = pathOf(eventPath.substringBeforeLast('/').substringBeforeLast('/', ""))
                        if (dir != null && mapped.any { dir.startsWith(it) }) {
                            rediscover = true
                            changed.add(dir)
                        }
                    }
                    event is VFileDeleteEvent || event is VFileMoveEvent -> pathOf(eventPath)?.let { path ->
                        // A deleted or moved directory may hold roots; inside a root it leaves the mixed count.
                        if (cache.any { it.path.startsWith(path) }) rediscover = true
                        if (event.file?.isDirectory == true && cache.any { path.startsWith(it.path) && path != it.path }) changed.add(path)
                    }
                }
            }
        }
        if (rediscover || changed.any { path -> cache.any { path.startsWith(it.path) } }) changed(changed, rediscover)
    }

    /** The cached roots, sorted by path; empty in a project without CVS roots. */
    fun roots(): List<Root> = cache

    /** The cached root that holds [file], the innermost one when roots are nested, or null. */
    fun rootFor(file: VirtualFile): Root? = rootFor(file.path)

    /** The cached root that holds the file at [path] (a VFS or file-system path), the innermost one, or null. */
    fun rootFor(path: String): Root? {
        val file = pathOf(path) ?: return null
        return cache.filter { file.startsWith(it.path) }.maxByOrNull { it.path.nameCount }
    }

    /** The indicator for the cached roots with [activeFile] in the active editor, or null without CVS roots. */
    fun indicator(activeFile: VirtualFile? = selectedFile()): Indicator? {
        val roots = cache
        if (roots.isEmpty()) return null
        val shown = activeFile?.let { rootFor(it) }?.takeIf { it in roots } ?: roots.first()
        val others = roots.count { it.status.state != shown.status.state }
        val text = if (others > 0) "${shown.status.text} +$others" else shown.status.text
        val tooltip = buildList {
            add(shown.status.tooltip)
            if (roots.size > 1) roots.forEach { add("${it.name}: ${it.status.text}") }
        }.joinToString("\n")
        return Indicator(text, tooltip, shown.status.state)
    }

    /**
     * The number of files of the working copy [root] on another branch than its root directory, for planning a branch
     * operation: the cached count when it is current for the root's present state, else the count of the root's
     * pending scan, waited for up to [timeoutMillis]. Before it is used, the root's mixed model is verified: the
     * directories whose CVS/Entries or CVS/Entries.Log changed on disk since they were counted are read again, even
     * when the IDE did not see the change (design decision 17). The root is walked here only when the service does
     * not know it, its last scan failed, its scan is held back by a running CVS command or the wait timed out.
     */
    fun mixedFiles(root: Path, timeoutMillis: Long = MIXED_WAIT_MILLIS): Int {
        val path = pathOf(root.toString()) ?: root
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis)
        var cached: RootStatus? = null
        synchronized(lock) {
            while (path !in unscanned) {
                val recomputation = scheduled != null || recomputing
                if (!recomputation && path !in scanRequested && path !in scanning) {
                    cached = cache.firstOrNull { it.path == path }?.status
                    break
                }
                // A scan held back by a running CVS command is not waited for: the root is walked here.
                if (!recomputation && commands.isBusy) break
                val left = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime())
                if (left <= 0) break
                lockObject.wait(left.coerceAtMost(WAIT_SLICE_MILLIS))
            }
        }
        // A count made for another state than the root's present one says nothing about it.
        val status = cached
        if (status != null && status.state == BranchState.read(path)) {
            verifiedCount(path, status.state, deadline)?.let { return it }
        }
        directCounts.incrementAndGet()
        return MixedScan.count(path)
    }

    /**
     * The mixed count of [root] in [state] after its model was verified and brought up to date on [scanExecutor]
     * (published when it changed), or null when the root has no complete model or the wait passed [deadline].
     */
    private fun verifiedCount(root: Path, state: BranchState, deadline: Long): Int? {
        val future = try {
            scanExecutor.submit<Int?> {
                val model = models[root]?.takeIf { it.complete } ?: return@submit null
                model.verify()
                model.run { dir ->
                    onScanDirectory(dir)
                    watch(dir)
                }
                val count = model.count(StickyTag.ofDirectoryTag(StickyTag.readDirectoryTag(root)))
                update { current ->
                    current.map {
                        if (it.path == root && it.status.state == state) it.copy(status = RootStatus.of(state, count)) else it
                    }
                }
                count.files
            }
        } catch (_: RejectedExecutionException) {
            return null
        }
        return try {
            future.get((deadline - System.nanoTime()).coerceAtLeast(0), TimeUnit.NANOSECONDS)
        } catch (_: TimeoutException) {
            future.cancel(false)
            null
        } catch (e: ExecutionException) {
            LOG.warn("Cannot verify the mixed count of the CVS working copy $root", e.cause)
            null
        }
    }

    /** [lock] as the monitor that [mixedFiles] waits on; notified when a recomputation or a root's scan ends. */
    @Suppress("PLATFORM_CLASS_MAPPED_TO_KOTLIN")
    private val lockObject: java.lang.Object get() = lock as java.lang.Object

    /** Schedules finding the roots again and recomputing all of them. */
    fun refresh() {
        request(rediscover = true, scanAll = true, paths = emptyList())
    }

    /**
     * Schedules recomputing the root states after [paths] changed: their roots get a new mixed scan; with
     * [rediscover] the roots are found again first.
     */
    internal fun changed(paths: Collection<Path>, rediscover: Boolean) {
        request(rediscover = rediscover, scanAll = false, paths = paths)
    }

    /** Waits until no recomputation is pending or running (test hook, design decision 16). */
    fun awaitRefresh() {
        while (true) {
            val futures = synchronized(lock) { listOfNotNull(scheduled ?: last, scanScheduled ?: lastScan) }
            futures.forEach { it.get(30, TimeUnit.SECONDS) }
            synchronized(lock) {
                val idle = scheduled == null && scanScheduled == null &&
                    last?.isDone != false && lastScan?.isDone != false
                if (idle) return
            }
        }
    }

    private fun request(rediscover: Boolean, scanAll: Boolean, paths: Collection<Path>) {
        if (disposed) return
        synchronized(lock) {
            rediscoverRequested = rediscoverRequested || rediscover
            scanAllRequested = scanAllRequested || scanAll
            changedPaths += paths
            if (scheduled == null) {
                val future = stateExecutor.schedule(::recompute, DEBOUNCE_MILLIS, TimeUnit.MILLISECONDS)
                scheduled = future
                last = future
            }
        }
    }

    /** Schedules a mixed scan of the roots in [requests] and of the roots still waiting for one. */
    private fun requestScan(requests: Map<Path, ScanRequest>) {
        if (disposed) return
        synchronized(lock) {
            for ((root, request) in requests) scanRequested.getOrPut(root) { ScanRequest() }.merge(request)
            if (scanScheduled == null && scanRequested.isNotEmpty()) {
                val future = scanExecutor.schedule(::scan, DEBOUNCE_MILLIS, TimeUnit.MILLISECONDS)
                scanScheduled = future
                lastScan = future
            }
        }
    }

    /**
     * Reads the state of every root and publishes it at once (design decision 7); the roots whose files changed, whose
     * state changed or that are new are then scanned for mixed files on [scanExecutor].
     */
    private fun recompute() {
        val (rediscover, scanAll, paths) = synchronized(lock) {
            scheduled = null
            recomputing = true
            Triple(rediscoverRequested, scanAllRequested, changedPaths.toList()).also {
                rediscoverRequested = false
                scanAllRequested = false
                changedPaths.clear()
            }
        }
        try {
            if (!disposed && !project.isDisposed) recomputeRoots(rediscover, scanAll, paths)
        } finally {
            synchronized(lock) {
                recomputing = false
                lockObject.notifyAll()
            }
        }
    }

    private fun recomputeRoots(rediscover: Boolean, scanAll: Boolean, paths: List<Path>) {
        try {
            val known = rootPaths
            val discovered = if (rediscover || known == null) discoverRoots() else known
            rootPaths = discovered
            // The models of roots that are gone are dropped on the thread that uses them.
            val kept = discovered.toSet()
            try {
                scanExecutor.execute { models.keys.retainAll(kept) }
            } catch (_: RejectedExecutionException) {
                // Disposed: no scan uses the models any more.
            }
            val states = discovered.map { it to BranchState.read(it) }
            var toScan: Map<Path, ScanRequest> = emptyMap()
            update { current ->
                val previous = current.associateBy { it.path }
                val roots = states.map { (path, state) ->
                    // A count made for another state says nothing about this one: 0 until the scan is done.
                    val kept = previous[path]?.status?.takeIf { it.state == state } ?: RootStatus(state)
                    Root(path, path.fileName?.toString() ?: path.toString(), kept)
                }
                // A refresh or a new root reads the whole working copy; a change reads its directories again; a state
                // change alone counts the kept model against the new state (design decisions 10, 11).
                toScan = roots.mapNotNull { root ->
                    val before = previous[root.path]
                    val request = ScanRequest(
                        full = scanAll || before == null,
                        dirty = paths.filterTo(LinkedHashSet()) { it.startsWith(root.path) },
                    )
                    val stateChanged = before != null && before.status.state != root.status.state
                    if (request.full || stateChanged || request.dirty.isNotEmpty()) root.path to request else null
                }.toMap()
                roots
            }
            // The roots not scanned now still need their own CVS directory watched, e.g. after a rediscovery.
            discovered.filter { it !in toScan }.forEach { watch(it) }
            requestScan(toScan)
        } catch (e: Exception) {
            LOG.warn("Cannot compute the CVS branch state", e)
        }
    }

    /**
     * Brings the mixed model of each requested root up to date and publishes its count (design decisions 9-12). A root
     * requested again or whose state changed meanwhile stops the scan; the model keeps what it read, and the scan is
     * repeated for the roots it did not finish; a change of another root does not stop it.
     */
    private fun scan() {
        val requests = synchronized(lock) {
            scanScheduled = null
            // Held back during a CVS command: the requested roots wait for the idle listener.
            if (commands.isBusy) emptyMap() else LinkedHashMap(scanRequested).also {
                scanRequested.clear()
                scanning += it.keys
            }
        }
        val entries = requests.entries.toList()
        for ((index, entry) in entries.withIndex()) {
            if (disposed || project.isDisposed) return
            val root = entry.key
            val request = entry.value
            // The count is made for the root's state now; it is published only while that state is still shown.
            val state = cache.firstOrNull { it.path == root }?.status?.state
            if (state == null) {
                // A root that disappeared at a rediscovery: its model goes too.
                models.remove(root)
                finished(root, failed = false)
                continue
            }
            val model = models.getOrPut(root) { MixedModel(root) }
            if (request.full) model.reset() else request.dirty.forEach(model::markDirty)
            val count = try {
                run(root, model) { dir ->
                    onScanDirectory(dir)
                    if (disposed || commands.isBusy || stale(root, state)) throw ScanStopped()
                    watch(dir)
                }
                model.count(StickyTag.ofDirectoryTag(StickyTag.readDirectoryTag(root)))
            } catch (_: ScanStopped) {
                requeue(root, entries.drop(index + 1))
                return
            } catch (e: Exception) {
                LOG.warn("Cannot scan the CVS working copy $root for mixed files", e)
                models.remove(root)
                finished(root, failed = true)
                continue
            }
            var outdated = false
            update { current ->
                if (stale(root, state)) {
                    outdated = true
                    current
                } else {
                    current.map { if (it.path == root) it.copy(status = RootStatus.of(it.status.state, count)) else it }
                }
            }
            if (outdated) {
                requeue(root, entries.drop(index + 1))
                return
            }
            finished(root, failed = false)
        }
    }

    /**
     * Runs [model] of [root] until it is complete, calling [onDirectory] before each directory it reads, and logs how
     * many directories it read since its last complete run, stopped runs included (design decision 12).
     */
    private fun run(root: Path, model: MixedModel, onDirectory: (Path) -> Unit) {
        model.run(onDirectory)
        val millis = TimeUnit.NANOSECONDS.toMillis(model.readNanos)
        val kind = if (model.fullRun) "full" else "incremental"
        LOG.info("CVS mixed scan of $root: ${model.directoriesRead} directories read in $millis ms ($kind)")
        model.directoriesRead = 0
        model.readNanos = 0
        model.fullRun = false
    }

    /** Whether a scan of [root] made for [state] is out of date: the root was requested again or its state changed. */
    private fun stale(root: Path, state: BranchState): Boolean =
        synchronized(lock) { root in scanRequested } || cache.firstOrNull { it.path == root }?.status?.state != state

    /**
     * Hands [root], whose model keeps its progress, and the [rest] of the running scan with their requests back as
     * requested, with no moment where neither holds them.
     */
    private fun requeue(root: Path, rest: List<Map.Entry<Path, ScanRequest>>) {
        synchronized(lock) {
            scanning.remove(root)
            scanning.removeAll(rest.map { it.key }.toSet())
            requestScan(linkedMapOf(root to ScanRequest()) + rest.associate { it.key to it.value })
            lockObject.notifyAll()
        }
    }

    /** Marks [root]'s scan as done, its count current unless it [failed], and wakes [mixedFiles]. */
    private fun finished(root: Path, failed: Boolean) {
        synchronized(lock) {
            scanning.remove(root)
            if (failed) unscanned.add(root) else unscanned.remove(root)
            lockObject.notifyAll()
        }
    }

    /** Thrown inside a mixed scan to stop it. */
    private class ScanStopped : RuntimeException(null, null, false, false)

    /**
     * Loads the children of the working-copy directory [dir] and of its `CVS` directory into the VFS, which reports
     * changes only for loaded files (as OpenCVS's `CvsEntriesManager.ensureFilesCached` does). It reads the disk and
     * writes nothing.
     */
    private fun watch(dir: Path) {
        val fileSystem = LocalFileSystem.getInstance()
        val directory = fileSystem.findFileByNioFile(dir) ?: return
        directory.children
        directory.findChild("CVS")?.children
    }

    /** Replaces the cache with [transform] of it and tells the listeners; the two executors never interleave here. */
    private fun update(transform: (List<Root>) -> List<Root>) {
        synchronized(cacheLock) { publish(transform(cache)) }
    }

    private fun publish(roots: List<Root>) {
        if (roots == cache || disposed || project.isDisposed) return
        val availabilityChanged = roots.isEmpty() != cache.isEmpty()
        cache = roots
        if (availabilityChanged) {
            // The status-bar widget exists only in a project with CVS roots (design decision 9).
            ApplicationManager.getApplication().invokeLater({
                project.service<StatusBarWidgetsManager>().updateWidget(BranchStatusBarWidgetFactory::class.java)
            }, project.disposed)
        }
        project.messageBus.syncPublisher(TOPIC).stateChanged()
    }

    /**
     * The working-copy roots inside the project's CVS mappings (design decision 17): a mapped working-copy directory
     * is a root itself; below a mapped directory that is not one, every working-copy directory found is a root and is
     * not descended into.
     */
    private fun discoverRoots(): List<Path> {
        discoveries.incrementAndGet()
        val vcsName = CvsVcs2.getKey().name
        val mapped = ProjectLevelVcsManager.getInstance(project).getDirectoryMappings()
            .filter { it.vcs == vcsName }
            .mapNotNull { mapping -> pathOf(mapping.directory.ifEmpty { project.basePath.orEmpty() }) }
        mappedDirs = mapped
        val roots = sortedSetOf<Path>(compareBy { it.toString() })
        for (dir in mapped) {
            if (TrackedDirectories.isWorkingCopyDirectory(dir)) roots.add(dir) else roots.addAll(workingCopiesBelow(dir))
        }
        return roots.toList()
    }

    private fun workingCopiesBelow(top: Path): List<Path> {
        val found = ArrayList<Path>()
        val pending = ArrayDeque(listOf(top))
        while (pending.isNotEmpty()) {
            if (disposed) break
            val dir = pending.removeFirst()
            if (!Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS)) continue
            if (TrackedDirectories.isWorkingCopyDirectory(dir)) {
                found.add(dir)
                continue
            }
            try {
                Files.newDirectoryStream(dir).use { stream ->
                    stream.filter { it.fileName.toString() != "CVS" && Files.isDirectory(it, LinkOption.NOFOLLOW_LINKS) }
                        .sortedBy { it.toString() }
                        .forEach { pending.add(it) }
                }
            } catch (_: IOException) {
                // An unreadable directory holds no root we could read either.
            } catch (_: SecurityException) {
            }
        }
        return found
    }

    // The service lookup instead of FileEditorManager.getInstance: compiled against build 263, where the class has a
    // Kotlin companion, getInstance would go through FileEditorManager.Companion, which builds 261/262 lack.
    private fun selectedFile(): VirtualFile? =
        if (project.isDisposed) null else project.getService(FileEditorManager::class.java).selectedFiles.firstOrNull()

    override fun dispose() {
        disposed = true
        synchronized(lock) {
            scheduled?.cancel(false)
            scanScheduled?.cancel(false)
        }
    }

    companion object {
        private val LOG = logger<BranchStateService>()

        /** How long changes are collected before the state is recomputed. */
        private const val DEBOUNCE_MILLIS = 300L

        /** How long [mixedFiles] waits for a pending scan before it walks the root itself. */
        private const val MIXED_WAIT_MILLIS = 60_000L

        /** How long [mixedFiles] waits before it looks at the pending work again, in case a wake-up was missed. */
        private const val WAIT_SLICE_MILLIS = 100L

        /** The administrative files whose change can change a root's state or mixed count. */
        private val STATE_FILES = setOf("Tag", "Entries", "Entries.Log")

        /** The administrative files that, next to `Entries`, make a directory a working-copy directory. */
        private val ROOT_FILES = setOf("Root", "Repository")

        @Topic.ProjectLevel
        val TOPIC: Topic<BranchStateListener> = Topic(BranchStateListener::class.java, Topic.BroadcastDirection.NONE)

        fun getInstance(project: Project): BranchStateService = project.service()

        /** [path] (a VFS or mapping path) as an absolute, normalized file-system path, or null if it is not one. */
        internal fun pathOf(path: String): Path? =
            try {
                if (path.isEmpty()) null else Path.of(path).toAbsolutePath().normalize()
            } catch (_: InvalidPathException) {
                null
            }
    }
}
