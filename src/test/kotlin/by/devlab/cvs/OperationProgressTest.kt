package by.devlab.cvs

import com.intellij.cvsSupport2.cvshandlers.CvsHandler
import com.intellij.cvsSupport2.cvshandlers.FileSetToBeUpdated
import com.intellij.cvsSupport2.cvsoperations.common.CvsCommandOperation
import com.intellij.openapi.progress.ProgressIndicator
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.progress.util.ProgressIndicatorBase
import com.intellij.testFramework.junit5.TestApplication
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.netbeans.lib.cvsclient.command.ICvsFiles
import org.netbeans.lib.cvsclient.file.DirectoryObject
import org.netbeans.lib.cvsclient.file.FileObject
import org.netbeans.lib.cvsclient.progress.RangeProgressViewer
import org.netbeans.lib.cvsclient.progress.receiving.FileInfoAndDirectoryResponseProgressHandler

/**
 * Capability cvs-operations, requirement "Operations report progress within the indicator's range".
 *
 * Drives the javacvs progress chain of an update (response progress handler, two range viewers) into the command
 * operation's indicator viewer, with the handler counting more files than it expected: the requested files list one
 * file twice, so its directory holds two files of one expected. The IDE's indicator rejects a fraction above 1.0.
 */
@TestApplication
class OperationProgressTest {

    @Test
    @DisplayName("Progress overshoot is clamped")
    fun progressOvershootIsClamped() {
        val indicator = RecordingIndicator()
        val file = FileObject.createInstance("/dir/a.txt")
        val requestedFiles = ICvsFiles { visitor ->
            visitor.handleFile(file, null, true)
            visitor.handleFile(file, null, true)
        }

        ProgressManager.getInstance().runProcess({
            val operationViewer = CvsCommandOperation.createIndicatorProgressViewer()
            val rootViewer = RangeProgressViewer(operationViewer, 0.5, 1.0)
            val commandViewer = RangeProgressViewer(rootViewer, 0.0, 1.0)
            val handler = FileInfoAndDirectoryResponseProgressHandler(commandViewer, requestedFiles)
            handler.processingDirectory(DirectoryObject.createInstance("/dir"))
            handler.processingDirectory(DirectoryObject.createInstance("/next"))
        }, indicator)

        assertClamped(indicator.fractions)
    }

    /** The handler of an operation counts file messages against the operation's estimate, which can be exceeded. */
    @Test
    @DisplayName("Progress overshoot is clamped (file messages)")
    fun progressOvershootIsClampedForFileMessages() {
        val indicator = RecordingIndicator()
        val handler = object : CvsHandler("test", FileSetToBeUpdated.EMPTY) {
            override fun getFilesToProcessCount(): Int = 1
            override fun getProgress(): ProgressIndicator = indicator
            override fun login(project: Project?): Boolean = true
            override fun isCanceled(): Boolean = false
        }

        handler.addFileMessage("U a.txt", null)
        handler.addFileMessage("U b.txt", null)

        assertClamped(indicator.fractions)
    }

    /** Requirement "Operation messages update the progress text at a bounded rate". */
    @Test
    @DisplayName("Rapid operation messages are throttled")
    fun rapidOperationMessagesAreThrottled() {
        val indicator = RecordingIndicator()
        val handler = ClockedHandler(indicator, files = 200)

        for (i in 1..100) {
            handler.addFileMessage("U f$i.txt", null)
            handler.now += 1_000_000 // 1 ms
        }
        handler.now = 150_000_000
        handler.addFileMessage("U late.txt", null)

        assertEquals(listOf("U f1.txt", "U late.txt"), indicator.texts2)
        assertEquals(101, indicator.fractions.size)
    }

    @Test
    @DisplayName("The last operation message is shown at the end")
    fun theLastOperationMessageIsShownAtTheEnd() {
        val indicator = RecordingIndicator()
        val handler = ClockedHandler(indicator, files = 3)

        handler.addFileMessage("U a.txt", null)
        handler.now += 10_000_000
        handler.addMessage("cvs server: Updating dir")
        handler.addFileMessage("U b.txt", null)
        handler.run(null, null)

        assertEquals(listOf("U a.txt", "U b.txt"), indicator.texts2)
    }

    /** A handler whose clock (nanoseconds) the test sets. */
    private class ClockedHandler(private val indicator: ProgressIndicator, private val files: Int) :
        CvsHandler("test", FileSetToBeUpdated.EMPTY) {
        var now = 0L
        override fun nanoTime(): Long = now
        override fun getFilesToProcessCount(): Int = files
        override fun getProgress(): ProgressIndicator = indicator
        override fun login(project: Project?): Boolean = true
        override fun isCanceled(): Boolean = false
    }

    private class RecordingIndicator : ProgressIndicatorBase() {
        val fractions = mutableListOf<Double>()
        val texts2 = mutableListOf<String>()

        override fun setFraction(fraction: Double) {
            fractions += fraction
            super.setFraction(fraction)
        }

        override fun setText2(text: String?) {
            texts2 += text.orEmpty()
            super.setText2(text)
        }
    }

    private fun assertClamped(fractions: List<Double>) {
        assertTrue(fractions.isNotEmpty(), "no progress was reported")
        assertTrue(fractions.all { it in 0.0..1.0 }, "fractions outside [0, 1]: $fractions")
        assertEquals(1.0, fractions.last())
    }
}
