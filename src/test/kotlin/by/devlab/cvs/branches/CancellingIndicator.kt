package by.devlab.cvs.branches

import com.intellij.openapi.progress.ProgressIndicator
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.progress.util.ProgressIndicatorBase
import java.nio.file.Path

/**
 * A test indicator that cancels itself (cancellable-branch-operations decision 11): at once when the operation starts
 * under it, or on the first file message of an update below a working-copy root.
 */
class CancellingIndicator private constructor(private val atOnce: Boolean, root: Path?) : ProgressIndicatorBase() {

    /**
     * The root as `<parent>/<root>/`, the end of the working-copy path an update's file message names (the repository
     * path `/cvsroot/<module>` does not match it); null once fired.
     */
    @Volatile
    private var armed: String? = root?.toAbsolutePath()?.normalize()?.let { "${it.parent.fileName}/${it.fileName}/" }

    // ProgressIndicatorBase.start() clears a cancel made before it, so "at once" cancels here.
    override fun start() {
        super.start()
        if (atOnce) cancel()
    }

    override fun setText2(text: String?) {
        super.setText2(text)
        val root = armed ?: return
        // OpenCVS's FileMessage shows `<action>: <absolute path>` (e.g. `Updating: C:\…`); the admin reader and the log
        // name paths without such a prefix, so a log before a merge's update does not fire it.
        val file = text?.let { FILE_MESSAGE.find(it)?.groupValues?.get(1) } ?: return
        if (file.replace('\\', '/').contains(root)) {
            armed = null
            cancel()
        }
    }

    companion object {
        private val FILE_MESSAGE = Regex("^[^:/\\\\]+: (.+)$")

        /** Cancelled as soon as the operation starts under it. */
        fun atOnce() = CancellingIndicator(true, null)

        /** Cancelled on the first file message of an update below [root]. */
        fun onFileOf(root: Path) = CancellingIndicator(false, root)
    }
}

/** Runs [action] on the calling thread under [indicator], as a background task runs its operation. */
fun <T> runCancellable(indicator: ProgressIndicator, action: () -> T): T =
    ProgressManager.getInstance().runProcess<T>(action, indicator)
