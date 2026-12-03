package by.devlab.cvs.branches

import com.intellij.openapi.progress.ProgressIndicator
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.progress.util.ProgressIndicatorBase
import java.nio.file.Path

/**
 * A test indicator that cancels itself (cancellable-branch-operations decision 11): at once when the operation starts
 * under it, or on the first file progress OpenCVS reports for a file of an armed working-copy root.
 */
class CancellingIndicator private constructor(private val atOnce: Boolean) : ProgressIndicatorBase() {

    /** The armed root as `<parent>/<root>`, the end of the working-copy path OpenCVS names a file below; or null. */
    @Volatile
    private var armed: String? = null

    /** Cancels on the first file progress below [root] from now on. */
    fun armFor(root: Path) {
        val normalized = root.toAbsolutePath().normalize()
        armed = "${normalized.parent.fileName}/${normalized.fileName}/"
    }

    // ProgressIndicatorBase.start() clears a cancel made before it, so "at once" cancels here.
    override fun start() {
        super.start()
        if (atOnce) cancel()
    }

    override fun setText2(text: String?) {
        super.setText2(text)
        val root = armed ?: return
        if (text != null && text.replace('\\', '/').contains(root)) {
            armed = null
            cancel()
        }
    }

    companion object {
        /** Cancelled as soon as the operation starts under it. */
        fun atOnce() = CancellingIndicator(true)

        /** Cancelled on the first file progress below [root]. */
        fun onFileOf(root: Path) = CancellingIndicator(false).apply { armFor(root) }

        /** Arms on its own call to [armFor]. */
        fun disarmed() = CancellingIndicator(false)
    }
}

/** Runs [action] on the calling thread under [indicator], as a background task runs its operation. */
fun <T> runCancellable(indicator: ProgressIndicator, action: () -> T): T =
    ProgressManager.getInstance().runProcess<T>(action, indicator)
