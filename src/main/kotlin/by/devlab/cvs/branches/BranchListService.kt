package by.devlab.cvs.branches

import com.intellij.cvsSupport2.cvshandlers.CommandCvsHandler
import com.intellij.cvsSupport2.cvsoperations.cvsLog.LogOperation
import com.intellij.notification.NotificationGroupManager
import com.intellij.notification.NotificationType
import com.intellij.openapi.Disposable
import com.intellij.openapi.components.PersistentStateComponent
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.State
import com.intellij.openapi.components.Storage
import com.intellij.openapi.components.StoragePathMacros
import com.intellij.openapi.components.service
import com.intellij.openapi.diagnostic.ControlFlowException
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.progress.ProcessCanceledException
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.progress.coroutineToIndicator
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.text.StringUtil
import com.intellij.platform.ide.progress.withBackgroundProgress
import com.intellij.util.messages.Topic
import com.intellij.util.xmlb.annotations.Attribute
import com.intellij.util.xmlb.annotations.Tag
import com.intellij.util.xmlb.annotations.XCollection
import com.intellij.vcsUtil.VcsUtil
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.netbeans.lib.cvsclient.command.log.LogInformation
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean

/** Told when a remembered branch list was loaded, changed or failed to load. */
fun interface BranchListListener {
    fun listsChanged()
}

/**
 * The remembered branch list of every CVS root of a project (design decisions 4, 5, 13, 18): kept in the workspace
 * file, loaded from the server only on request ([load]) with a header-only `log` over the root, in a cancellable
 * background task of the service's [scope], which ends with the project. Reading a list never contacts the server.
 */
@Service(Service.Level.PROJECT)
@State(name = "LibreCVS.BranchLists", storages = [Storage(StoragePathMacros.WORKSPACE_FILE)])
class BranchListService(
    private val project: Project,
    private val scope: CoroutineScope,
) : PersistentStateComponent<BranchListService.ListsState>, Disposable {

    /**
     * A root's remembered [branches], sorted, and when they were loaded from the server ([loadedAt], epoch millis);
     * [files] is the number of the root's files, [coverage] the number of them carrying each branch and [missingDirs]
     * the number of the root's directories holding files with none carrying it (design decisions 20, 23). Absent
     * counts (a branch made through New Branch… or recreated, a list remembered before the counts) mean the whole root.
     */
    data class BranchList(
        val branches: List<String>,
        val loadedAt: Long,
        val files: Int? = null,
        val coverage: Map<String, Int> = emptyMap(),
        val missingDirs: Map<String, Int> = emptyMap(),
    ) {
        /**
         * How much of the root [branch] covers when some directory with files has none carrying it, or null for the
         * whole root: a file added on the trunk after branching, next to files with the branch, does not count
         * (design decision 23).
         */
        fun partial(branch: String): Coverage? {
            val total = files ?: return null
            val covered = coverage[branch] ?: return null
            val missing = missingDirs[branch] ?: return null
            return if (missing > 0) Coverage(covered, total) else null
        }
    }

    /** A branch carried by [files] of the root's [total] files. */
    data class Coverage(val files: Int, val total: Int)

    /** The persistent state: one entry per root. */
    class ListsState {
        @get:XCollection(style = XCollection.Style.v2)
        var roots: MutableList<RootList> = ArrayList()
    }

    /** One root's list in the workspace file. */
    @Tag("root")
    class RootList {
        @get:Attribute
        var path: String = ""

        @get:Attribute
        var loadedAt: Long = 0

        @get:XCollection(style = XCollection.Style.v2, elementName = "branch", valueAttributeName = "name")
        var branches: MutableList<String> = ArrayList()

        /** The number of the root's files, or -1 when unknown (a list stored before the counts). */
        @get:Attribute
        var files: Int = -1

        @get:XCollection(style = XCollection.Style.v2)
        var counts: MutableList<BranchCount> = ArrayList()
    }

    /** How many files of a root carry [branch]. */
    @Tag("count")
    class BranchCount {
        @get:Attribute
        var branch: String = ""

        @get:Attribute
        var files: Int = 0

        /** The root's directories holding files with none carrying [branch], or -1 when unknown. */
        @get:Attribute
        var missingDirs: Int = -1
    }

    /** One load runs at a time; the roots of a load are loaded one after another. */
    private val oneLoad = Mutex()

    private val lock = Any()

    /** The lists by normalized root path; guarded by [lock]. */
    private val lists = LinkedHashMap<Path, BranchList>()

    /** The roots whose load is requested or running, and the last load error per root; guarded by [lock]. */
    private val loading = HashSet<Path>()
    private val errors = HashMap<Path, String>()

    /** The loads submitted and not yet finished; guarded by [lock]. */
    private val pending = ArrayList<Job>()

    @Volatile
    private var disposed = false

    /** The remembered list of [root], or null when none was loaded yet. */
    fun list(root: Path): BranchList? = synchronized(lock) { lists[key(root)] }

    /** Whether a load of [root]'s list is requested or running. */
    fun isLoading(root: Path): Boolean = synchronized(lock) { key(root) in loading }

    /** Why the last load of [root]'s list failed, or null when it did not fail. */
    fun error(root: Path): String? = synchronized(lock) { errors[key(root)] }

    /**
     * Loads the lists of [roots] from the server in the background, one root after another; a root whose load is
     * already requested is not requested again. Each finished root is published on [TOPIC]; a failed one keeps its
     * previous list and records the error. The load shows its progress as a cancellable background task and stops
     * when the project closes; a stopped load records no error. When [notify] (a refresh the user chose), roots whose
     * load failed are named in one warning notification.
     */
    fun load(roots: Collection<Path>, notify: Boolean = true) {
        if (disposed) return
        val requested = synchronized(lock) {
            roots.map(::key).distinct().filter { loading.add(it) }.onEach { errors.remove(it) }
        }
        if (requested.isEmpty()) return
        val started = AtomicBoolean()
        var next = 0
        val job = scope.launch(Dispatchers.IO) {
            started.set(true)
            try {
                oneLoad.withLock {
                    withBackgroundProgress(project, TITLE, cancellable = true) {
                        while (next < requested.size && !project.isDisposed) {
                            val root = requested[next++]
                            // loadRoot ends its own root's loading, also when it throws.
                            coroutineToIndicator { _ -> loadRoot(root) }
                        }
                    }
                }
            } finally {
                // Roots not reached (a cancel, a disposed project) are no longer loading.
                synchronized(lock) { loading.removeAll(requested.subList(next, requested.size).toSet()) }
                publish()
            }
            if (notify) notifyFailures(requested)
        }
        // A load cancelled before it started (the project closing) leaves no root loading.
        job.invokeOnCompletion {
            if (!started.get()) synchronized(lock) { loading.removeAll(requested.toSet()) }
        }
        synchronized(lock) {
            pending.removeAll { it.isCompleted }
            pending += job
        }
        publish()
    }

    /** One warning notification naming each of [roots] whose last load failed, by the error's first line. */
    private fun notifyFailures(roots: List<Path>) {
        val failed = synchronized(lock) { roots.mapNotNull { root -> errors[root]?.let { root to it } } }
        if (failed.isEmpty() || disposed || project.isDisposed) return
        val text = failed.joinToString("\n") { (root, error) -> "${root.fileName}: ${firstLine(error)}" }
        NotificationGroupManager.getInstance().getNotificationGroup("LibreCVS")
            .createNotification(
                "Cannot refresh the CVS branch list",
                StringUtil.escapeXmlEntities(text).replace("\n", "<br>"),
                NotificationType.WARNING,
            )
            .notify(project)
    }

    /** Drops the counts of [branch] in [root]'s list: it covers the whole root until the next load (design decision 24). */
    fun forget(root: Path, branch: String) {
        synchronized(lock) {
            val key = key(root)
            val list = lists[key] ?: return
            lists[key] = list.copy(coverage = list.coverage - branch, missingDirs = list.missingDirs - branch)
        }
        publish()
    }

    /**
     * Drops [branch] and its counts from the remembered list of [root] without contacting the server (cvs-branch-delete
     * decision 12).
     */
    fun remove(root: Path, branch: String) {
        synchronized(lock) {
            val key = key(root)
            val list = lists[key] ?: return
            if (branch !in list.branches) return
            lists[key] = list.copy(
                branches = list.branches - branch,
                coverage = list.coverage - branch,
                missingDirs = list.missingDirs - branch,
            )
        }
        publish()
    }

    /** Adds [branch] to the remembered list of [root] without contacting the server (design decision 5). */
    fun add(root: Path, branch: String) {
        synchronized(lock) {
            val key = key(root)
            val list = lists[key] ?: return
            if (branch in list.branches) return
            lists[key] = list.copy(branches = (list.branches + branch).sorted())
        }
        publish()
    }

    /**
     * Waits until every requested load has finished, at most 60 seconds per round (test hook). A plain wait on the
     * jobs' completion, not kotlinx `runBlocking`, which 2026.1 and 2026.2 cannot resolve (verify-plugin-runblocking).
     */
    fun awaitLoad() {
        while (true) {
            val jobs = synchronized(lock) { pending.toList() }
            if (jobs.isEmpty()) return
            val finished = CountDownLatch(jobs.size)
            jobs.forEach { it.invokeOnCompletion { finished.countDown() } }
            if (!finished.await(60, TimeUnit.SECONDS)) throw TimeoutException("CVS branch loads did not finish in 60 seconds")
            synchronized(lock) { pending.removeAll { it.isCompleted } }
        }
    }

    /** Sets [root]'s list (test hook). */
    internal fun set(
        root: Path,
        branches: Collection<String>,
        loadedAt: Long,
        files: Int? = null,
        coverage: Map<String, Int> = emptyMap(),
        missingDirs: Map<String, Int> = emptyMap(),
    ) {
        synchronized(lock) { lists[key(root)] = BranchList(branches.distinct().sorted(), loadedAt, files, coverage, missingDirs) }
        publish()
    }

    /** Records [error] as the last load error of [root] (test hook). */
    internal fun setError(root: Path, error: String) {
        synchronized(lock) { errors[key(root)] = error }
        publish()
    }

    private fun loadRoot(root: Path) {
        try {
            val log = BranchLog.read(project, root)
            synchronized(lock) {
                lists[root] = BranchList(log.branches.sorted(), System.currentTimeMillis(), log.files, log.coverage, log.missingDirs)
            }
        } catch (e: Exception) {
            // A cancel or another control-flow exception ends the load; it is not the root's error (decision 22).
            if (e is ControlFlowException) throw e
            // A cancel can also surface as the error of the interrupted connection.
            if (ProgressManager.getInstance().progressIndicator?.isCanceled == true) throw ProcessCanceledException(e)
            LOG.warn("Cannot load the CVS branches of $root", e)
            synchronized(lock) { errors[root] = e.message ?: e.toString() }
        } finally {
            synchronized(lock) { loading.remove(root) }
            publish()
        }
    }

    private fun publish() {
        if (disposed || project.isDisposed) return
        project.messageBus.syncPublisher(TOPIC).listsChanged()
    }

    override fun getState(): ListsState = synchronized(lock) {
        ListsState().apply {
            lists.forEach { (path, list) ->
                roots += RootList().apply {
                    this.path = path.toString()
                    loadedAt = list.loadedAt
                    branches = list.branches.toMutableList()
                    files = list.files ?: -1
                    counts = list.coverage.entries.sortedBy { it.key }.mapTo(ArrayList()) { (name, count) ->
                        BranchCount().apply {
                            branch = name
                            files = count
                            missingDirs = list.missingDirs[name] ?: -1
                        }
                    }
                }
            }
        }
    }

    override fun loadState(state: ListsState) {
        synchronized(lock) {
            lists.clear()
            for (root in state.roots) {
                val path = BranchStateService.pathOf(root.path) ?: continue
                val files = root.files.takeIf { it >= 0 }
                val coverage = if (files == null) emptyMap() else root.counts.associate { it.branch to it.files }
                val missingDirs = if (files == null) emptyMap() else root.counts.filter { it.missingDirs >= 0 }.associate { it.branch to it.missingDirs }
                lists[path] = BranchList(root.branches.distinct().sorted(), root.loadedAt, files, coverage, missingDirs)
            }
        }
    }

    override fun dispose() {
        disposed = true
        // The platform cancels the scope when the project closes; cancelling here too stops a running load at once.
        scope.cancel()
    }

    companion object {
        private val LOG = logger<BranchListService>()

        /** The title of a load's background task. */
        const val TITLE = "Loading CVS branches"

        /** The first non-blank line of [error], trimmed, or null without one (design decision 22). */
        fun firstLine(error: String?): String? = error?.lineSequence()?.firstOrNull { it.isNotBlank() }?.trim()

        @Topic.ProjectLevel
        val TOPIC: Topic<BranchListListener> = Topic(BranchListListener::class.java, Topic.BroadcastDirection.NONE)

        fun getInstance(project: Project): BranchListService = project.service()

        /** [root] as the key of the lists: absolute and normalized, the same for `C:\x` and `C:/x`. */
        private fun key(root: Path): Path = BranchStateService.pathOf(root.toString()) ?: root
    }
}

/** Reads the branch names of a working-copy root from the server (design decisions 13, 18, 20). */
internal object BranchLog {

    /**
     * What one `log` of a root gives: its [branches], the number of its [files] and, per branch, how many of them carry
     * it ([coverage]) and how many directories holding files have none carrying it ([missingDirs]). A file only in the
     * repository's Attic (removed on the trunk) is not one of the root's files.
     */
    class Result(val branches: Set<String>, val files: Int, val coverage: Map<String, Int>, val missingDirs: Map<String, Int>)

    /**
     * The branches of the working copy [root]: a header-only `log` over the root through OpenCVS's [LogOperation], as
     * the branch chooser runs it, keeping only the symbolic names on branch revision numbers. Throws on any CVS error.
     */
    fun read(project: Project, root: Path): Result {
        val operation = BranchLogOperation(root)
        CvsRunner.run(project, CommandCvsHandler("Load CVS branches", operation, true))?.let { throw IllegalStateException(it) }
        val missingDirs = operation.branches.associateWith { branch ->
            operation.directories.size - operation.directoriesWith[branch].orEmpty().size
        }
        return Result(operation.branches, operation.files, operation.coverage, missingDirs)
    }

    /**
     * Whether [revision] is a branch number: `x.y.0.n` (a branch made with `tag -b`), or `x.y.z` with an odd number of
     * parts (the vendor branch of an import). A plain tag's number has an even number of parts and no `0` before the
     * last one.
     */
    fun isBranchRevision(revision: String): Boolean {
        val parts = revision.trim().split('.')
        if (parts.any { part -> part.isEmpty() || part.any { !it.isDigit() } }) return false
        return when {
            parts.size >= 3 && parts.size % 2 == 1 -> true
            parts.size >= 4 && parts.size % 2 == 0 -> parts[parts.size - 2] == "0"
            else -> false
        }
    }

    /** OpenCVS's header-only log, keeping the names on branch revisions from each file's [LogInformation]. */
    private class BranchLogOperation(root: Path) : LogOperation(listOf(VcsUtil.getFilePath(root.toFile(), true))) {
        val branches = HashSet<String>()
        var files = 0
        val coverage = HashMap<String, Int>()

        /** The repository directories holding the root's files, and those holding a file with each branch. */
        val directories = HashSet<String>()
        val directoriesWith = HashMap<String, MutableSet<String>>()

        override fun fileInfoGenerated(info: Any?) {
            super.fileInfoGenerated(info)
            if (info is LogInformation) {
                val names = info.allSymbolicNames.filter { isBranchRevision(it.revision) }.map { it.name }.toSet()
                branches += names
                if (!inAttic(info)) {
                    files++
                    names.forEach { coverage.merge(it, 1, Int::plus) }
                    val directory = directoryOf(info)
                    directories += directory
                    names.forEach { directoriesWith.getOrPut(it, ::HashSet) += directory }
                }
            }
        }

        /** The repository directory of the file's RCS file (or of its working file when the server named none). */
        private fun directoryOf(info: LogInformation): String =
            info.rcsFileName?.replace('\\', '/')?.substringBeforeLast('/', "")
                ?: info.file?.parentFile?.path.orEmpty()

        /** Whether the file is in the repository's Attic: removed on the trunk, so not in a trunk working copy. */
        private fun inAttic(info: LogInformation): Boolean =
            info.rcsFileName?.replace('\\', '/')?.contains("/Attic/") == true
    }
}
