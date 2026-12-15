package by.devlab.cvs.history

import by.devlab.cvs.branches.CvsRunner
import by.devlab.cvs.errors.CvsErrorNotifier
import by.devlab.cvs.errors.CvsErrorPresenter
import com.intellij.cvsSupport2.changeBrowser.CvsChangeList
import com.intellij.cvsSupport2.changeBrowser.CvsChangeList.FileRevision
import com.intellij.cvsSupport2.connections.CvsEnvironment
import com.intellij.cvsSupport2.connections.CvsRootProvider
import com.intellij.cvsSupport2.cvshandlers.CommandCvsHandler
import com.intellij.cvsSupport2.cvsoperations.common.CvsExecutionEnvironment
import com.intellij.cvsSupport2.cvsoperations.common.LocalPathIndifferentOperation
import com.intellij.cvsSupport2.cvsoperations.cvsLog.RlogCommand
import com.intellij.notification.Notification
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.components.Service
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.progress.ProcessCanceledException
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.vcs.VcsException
import org.jetbrains.annotations.TestOnly
import org.netbeans.lib.cvsclient.command.Command
import org.netbeans.lib.cvsclient.command.log.LogInformation
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * The shown tags of the project's CVS roots for the Repository view (repository-tags design decisions 11, 12, 14, 17).
 *
 * Per CVS root (`CvsEnvironment.getCvsRootAsString()`) it keeps a [TagIndex] snapshot, replaced as a whole, read by
 * the row decorator, the Tags column and the changed-files tree. A history load reads the tags of its module with one
 * header-only `rlog -h` in the background, only while a Repository panel is open; tagging corrects them in place.
 */
@Service(Service.Level.PROJECT)
class RepositoryTags(private val project: Project) : Disposable {

    private val indices = ConcurrentHashMap<String, TagIndex>()
    private val panels = ConcurrentHashMap<String, AtomicInteger>()
    private val listeners = CopyOnWriteArrayList<() -> Unit>()
    private val pending = ConcurrentHashMap.newKeySet<CompletableFuture<Unit>>()
    private val loads = AtomicInteger()

    /** The open failure notification of a tag read, by CVS root and module. */
    private val failures = ConcurrentHashMap<Pair<String, String>, Notification>()

    /** The loaded tags of [root], or null when they were never loaded (or every load failed). */
    fun index(root: String): TagIndex? = indices[root]

    /** The text the row of [changeset] shows: empty while the tags of its root are not loaded. */
    fun rowText(changeset: CvsChangeList): String =
        index(changeset.environment.cvsRootAsString)?.rowText(changeset.fileRevisions).orEmpty()

    /** The shown tags of [file] of [changeset]; empty while the tags of its root are not loaded. */
    fun tagsOf(changeset: CvsChangeList, file: FileRevision): List<String> =
        index(changeset.environment.cvsRootAsString)?.tagsOf(file.path(), file.number()).orEmpty()

    /** Whether [file] of [changeset] is shown as untagged: never while the tags of its root are not loaded. */
    fun isUntagged(changeset: CvsChangeList, file: FileRevision): Boolean =
        index(changeset.environment.cvsRootAsString)?.isUntagged(file.path(), file.number(), file.removal()) ?: false

    /** A Repository panel showing [root] opened: history loads of that root read its tags from now on. */
    fun panelOpened(root: String) {
        panels.computeIfAbsent(root) { AtomicInteger() }.incrementAndGet()
    }

    /** A Repository panel showing [root] closed. */
    fun panelClosed(root: String) {
        panels[root]?.updateAndGet { maxOf(0, it - 1) }
    }

    /** Whether a Repository panel shows [root]. */
    private fun shown(root: String): Boolean = (panels[root]?.get() ?: 0) > 0

    /** The provider loaded the history of [module] of [environment]: reads its tags if a panel shows that root. */
    fun historyLoaded(environment: CvsEnvironment, module: String) {
        if (environment.isOffline || !shown(environment.cvsRootAsString)) return
        reload(environment, module)
    }

    /**
     * Reads the tags of every file of [module] with one `rlog -h` on a pooled thread; on success they replace that
     * module's paths in the root's snapshot and the listeners are told, on failure the root keeps what it had and the
     * user gets an error notification with Retry (no dialog).
     */
    fun reload(environment: CvsEnvironment, module: String): CompletableFuture<Unit> {
        loads.incrementAndGet()
        val future = CompletableFuture<Unit>()
        pending += future
        future.whenComplete { _, _ -> pending -= future }
        ApplicationManager.getApplication().executeOnPooledThread {
            try {
                load(environment, module) { failure -> notifyFailure(environment, module, failure) }
            } finally {
                future.complete(Unit)
            }
        }
        return future
    }

    /**
     * Reads the tags of every file of [module] on the calling thread, as [reload] does; whether they were read. A
     * failure is logged and not notified: the caller says itself what an incomplete read means. A cancel of the
     * current progress indicator ends it with [ProcessCanceledException].
     */
    fun load(environment: CvsEnvironment, module: String): Boolean = load(environment, module) {}

    private fun load(environment: CvsEnvironment, module: String, onFailure: (CvsRunner.Failure) -> Unit): Boolean = try {
        read(environment, module, onFailure)
    } catch (e: ProcessCanceledException) {
        throw e
    } catch (e: Throwable) {
        val cvsRoot = environment.cvsRootAsString
        val shownRoot = CvsErrorPresenter.rootWithoutPassword(cvsRoot)
        val details = CvsErrorPresenter.details(e, cvsRoot)
        // The messages of the failure may quote a password of the root: then the details stand in for the stack trace.
        if (shownRoot == cvsRoot) LOG.warn("Could not read the tags of $module from $shownRoot", e)
        else LOG.warn("Could not read the tags of $module from $shownRoot\n$details")
        onFailure(CvsRunner.Failure(CvsErrorPresenter.text(e), details))
        false
    }

    /**
     * One error notification per root and module: a history load repeats the read, so a new failure closes the
     * notification of the previous one. Retry reads the tags of the same module again.
     */
    private fun notifyFailure(environment: CvsEnvironment, module: String, failure: CvsRunner.Failure) {
        if (project.isDisposed) return
        val notification = CvsErrorNotifier.notify(project, "Cannot load the CVS tags", "$module: ${failure.text}", failure.details) {
            if (!project.isDisposed) reload(environment, module)
        }
        failures.put(environment.cvsRootAsString to module, notification)?.expire()
    }

    private fun read(environment: CvsEnvironment, module: String, onFailure: (CvsRunner.Failure) -> Unit): Boolean {
        if (project.isDisposed) return false
        val operation = TagsOperation(environment, module)
        val missing = mutableListOf<String>()
        val failure = CvsRunner.failure(project, CommandCvsHandler("Load tags", operation, false), onMessage = { message ->
            if (CANNOT_FIND.matches(message.trim())) missing += message.trim()
        }) ?: missing.firstOrNull()?.let { CvsRunner.Failure(CvsErrorPresenter.text(VcsException(it)), it) }
        if (failure != null) {
            val shownRoot = CvsErrorPresenter.rootWithoutPassword(environment.cvsRootAsString)
            LOG.warn("Could not read the tags of $module from $shownRoot: ${failure.text}")
            onFailure(failure)
            return false
        }
        val loaded = TagIndex.build(operation.names)
        indices.compute(environment.cvsRootAsString) { _, current -> (current ?: TagIndex.EMPTY).replacing(module, loaded) }
        // The tags are read: a notification of an earlier failure of this read says nothing true any more.
        failures.remove(environment.cvsRootAsString to module)?.expire()
        changed()
        return true
    }

    /**
     * [tag] was put on the revisions [heads] (repository path → revision) of [root]: with [move] it leaves the other
     * revisions of those paths, otherwise only paths without it get it (design decisions 14, 17b). Skipped when the
     * root's tags were never loaded.
     */
    fun tagged(root: String, tag: String, heads: Map<String, String>, move: Boolean) {
        if (heads.isEmpty()) return
        val updated = indices.computeIfPresent(root) { _, index -> if (move) index.moved(tag, heads) else index.added(tag, heads) }
        if (updated != null) changed()
    }

    /** Calls [listener] (on any thread) whenever shown tags change, until [parent] is disposed. */
    fun addListener(parent: Disposable, listener: () -> Unit) {
        listeners += listener
        Disposer.register(parent) { listeners -= listener }
    }

    private fun changed() = listeners.forEach { it() }

    /** How many tag reads were started. */
    @get:TestOnly
    val loadCount: Int get() = loads.get()

    /** Waits for the tag reads started so far. */
    @TestOnly
    fun awaitLoads() {
        pending.toList().forEach { it.get(120, TimeUnit.SECONDS) }
    }

    /** Puts [index] as the loaded tags of [root]. */
    @TestOnly
    fun put(root: String, index: TagIndex) {
        indices[root] = index
        changed()
    }

    override fun dispose() {
        listeners.clear()
    }

    /** `rlog -h <module>`: the symbolic names of every file, without `-S` (cvs 1.11 then drops every header) or `-N`. */
    private class TagsOperation(environment: CvsEnvironment, private val module: String) :
        LocalPathIndifferentOperation(environment) {
        /** Repository path → (tag, revision) pairs of every file read so far. */
        val names = HashMap<String, List<Pair<String, String>>>()

        override fun createCommand(root: CvsRootProvider, environment: CvsExecutionEnvironment): Command =
            RlogCommand().apply {
                setModuleName(module)
                setHeadersOnly(true)
                setNoTags(false)
                setSuppressEmptyHeaders(false)
            }

        override fun getOperationName(): String = "rlog"

        override fun fileInfoGenerated(info: Any?) {
            super.fileInfoGenerated(info)
            if (info !is LogInformation) return
            val path = TagIndex.repositoryPath(myEnvironment.repository, info.rcsFileName, module) ?: return
            names[path] = info.allSymbolicNames.map { it.name to it.revision }
        }
    }

    companion object {
        @JvmStatic
        fun getInstance(project: Project): RepositoryTags = project.getService(RepositoryTags::class.java)

        /** "cvs rlog: cannot find module `module' - ignored" (also from `cvs server`). */
        private val CANNOT_FIND = Regex("""\S+ [^:]+: cannot find module `.+' - ignored""")

        private val LOG = logger<RepositoryTags>()
    }
}
