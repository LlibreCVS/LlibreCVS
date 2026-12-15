package by.devlab.cvs.errors

import com.intellij.cvsSupport2.application.CvsEntriesManager
import com.intellij.cvsSupport2.connections.CvsEnvironment
import com.intellij.cvsSupport2.errorHandling.CvsException
import com.intellij.openapi.cvsIntegration.CvsResult
import com.intellij.openapi.vcs.FilePath
import com.intellij.openapi.vcs.VcsException

/** Tells a command that sent nothing because a CVS root of its files is in offline mode from one that succeeded. */
object OfflineRoots {

    /**
     * The offline-root error for the first of [files] whose directory belongs to a CVS root in offline mode, or null
     * when none does. The login of such a root answers "no" without an error, so the command does not start and
     * reports nothing.
     */
    @JvmStatic
    fun error(files: Array<FilePath>): CvsException? {
        val entries = CvsEntriesManager.getInstance()
        for (file in files) {
            val existing = file.virtualFile
            val directory = (if (existing != null && existing.isDirectory) existing else file.virtualFileParent) ?: continue
            val settings = entries.getCvsConnectionSettingsFor(directory)
            // The settings of a directory without a readable CVS root (e.g. one the commit pruned) are not valid and
            // always answer "offline".
            if (settings.isValid && settings.isOffline) return CvsException(CvsErrorPresenter.OFFLINE, settings.cvsRootAsString)
        }
        return null
    }

    @JvmStatic
    fun notStarted(roots: Collection<CvsEnvironment>, reported: List<VcsException>): CvsException? = null

    /** Adds [error] of [files] to [result] when the command reported no error and was not cancelled. */
    @JvmStatic
    fun report(result: CvsResult, files: Array<FilePath>) {
        if (result.hasErrors() || result.isCanceled) return
        error(files)?.let(result::addError)
    }
}
