package by.devlab.cvs.update

import by.devlab.cvs.CvsTestSession
import by.devlab.cvs.TestData
import com.intellij.cvsSupport2.CvsUpdateEnvironment
import com.intellij.cvsSupport2.config.CvsConfiguration
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.options.Configurable
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.testFramework.junit5.TestApplication
import com.intellij.testFramework.junit5.fixture.projectFixture
import com.intellij.testFramework.junit5.fixture.tempPathFixture
import com.intellij.vcsUtil.VcsUtil
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.RegisterExtension
import java.nio.file.Path
import java.text.SimpleDateFormat
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * Capability cvs-operations, requirements "Update shows its options when a date or tag is saved", "Update shows its
 * options when a merge is saved" and "The saved update date is sent in UTC". The IDE calls `UpdateEnvironment.validateOptions` on the UI thread before every update and
 * stops the update when it returns false; the tests call it the same way, then update when it allows.
 */
@TestApplication
class UpdateOptionsGateTest {

    companion object {
        @JvmField
        @RegisterExtension
        val session = CvsTestSession()

        const val FILE = "file.txt"

        /** The format in which the Update dialog saves a date: the IDE's zone, no zone in the text. */
        fun dialogText(instant: Instant): String =
            SimpleDateFormat("EEE MMM dd HH:mm:ss yyyy", Locale.US).format(Date.from(instant))
    }

    private val project = projectFixture(tempPathFixture(), openAfterCreation = true)

    /** Records the dialogs asked for and answers them as told. */
    private class TestPrompt(var ideShows: Boolean = false, var ok: Boolean = true) : UpdateOptionsPrompt {
        val shown = mutableListOf<Configurable>()
        var requestsWhenShown = -1
        var onShow: () -> Unit = {}
        override fun ideShowsOptions(project: Project): Boolean = ideShows
        override fun showOptions(project: Project, configurable: Configurable, scopeName: String): Boolean {
            shown += configurable
            onShow()
            return ok
        }
    }

    @AfterEach
    fun resetSettings() {
        val configuration = CvsConfiguration.getInstance(project.get())
        configuration.UPDATE_DATE_OR_REVISION_SETTINGS.apply {
            USE_DATE = false; USE_BRANCH = false; DATE = ""; BRANCH = ""
        }
        configuration.MERGING_MODE = CvsConfiguration.DO_NOT_MERGE
        configuration.MERGE_WITH_BRANCH1_NAME = "HEAD"
        configuration.MERGE_WITH_BRANCH2_NAME = "HEAD"
    }

    /** A working copy of a one-file module with two later commits ("second", then "third") 4 s apart. */
    private class History(val root: Path, val between: Instant)

    private fun history(module: String): History {
        val seed = session.newDirectory("$module-seed")
        TestData.write(seed.resolve(FILE), "first\n".toByteArray())
        session.importModule("alice", seed, module)
        val root = session.checkout("alice", module, session.newDirectory("$module-wc"))
        session.mapToCvs(project.get(), root)
        Thread.sleep(1_100)
        TestData.edit(root.resolve(FILE), "second\n".toByteArray())
        session.commit(project.get(), listOf(root.resolve(FILE)), "second")
        Thread.sleep(1_100)
        val between = Instant.now().truncatedTo(ChronoUnit.SECONDS)
        Thread.sleep(1_100)
        TestData.edit(root.resolve(FILE), "third\n".toByteArray())
        session.commit(project.get(), listOf(root.resolve(FILE)), "third")
        return History(root, between)
    }

    /** A working copy of a one-file module without later commits, for the tests that never update (test-diet-changesets decision 6). */
    private fun checkout(module: String): Path {
        val seed = session.newDirectory("$module-seed")
        TestData.write(seed.resolve(FILE), "first\n".toByteArray())
        session.importModule("alice", seed, module)
        val root = session.checkout("alice", module, session.newDirectory("$module-wc"))
        session.mapToCvs(project.get(), root)
        return root
    }

    private fun validate(root: Path, prompt: TestPrompt): Boolean {
        UpdateOptionsGate.getInstance(project.get()).prompt = prompt
        val roots = listOf(VcsUtil.getFilePath(LocalFileSystem.getInstance().refreshAndFindFileByNioFile(root)!!))
        var allowed = false
        ApplicationManager.getApplication().invokeAndWait { allowed = CvsUpdateEnvironment(project.get()).validateOptions(roots) }
        return allowed
    }

    private fun saveDate(instant: Instant) {
        CvsConfiguration.getInstance(project.get()).UPDATE_DATE_OR_REVISION_SETTINGS.apply {
            USE_DATE = true; DATE = dialogText(instant)
        }
    }

    private fun requestCount() = session.server.requestLines().size

    @Test
    @DisplayName("Saved date opens the options before the update")
    fun savedDateOpensTheOptionsBeforeTheUpdate() {
        val history = history("gate-date")
        saveDate(history.between)
        val prompt = TestPrompt()
        val before = requestCount()
        prompt.onShow = { prompt.requestsWhenShown = requestCount() }

        assertTrue(validate(history.root, prompt))

        assertEquals(1, prompt.shown.size, "the Update options were shown once")
        assertEquals("UpdateConfigurable", prompt.shown.single().javaClass.simpleName)
        assertEquals(before, prompt.requestsWhenShown, "nothing was sent to the server before the dialog")
        session.update(project.get(), history.root)
        assertEquals("second\n", TestData.text(history.root.resolve(FILE), Charsets.UTF_8))
    }

    @Test
    @DisplayName("Saved tag opens the options before the update")
    fun savedTagOpensTheOptionsBeforeTheUpdate() {
        val root = checkout("gate-tag")
        CvsConfiguration.getInstance(project.get()).UPDATE_DATE_OR_REVISION_SETTINGS.apply { USE_BRANCH = true; BRANCH = "start" }
        val prompt = TestPrompt()
        val before = requestCount()
        prompt.onShow = { prompt.requestsWhenShown = requestCount() }

        assertTrue(validate(root, prompt))

        assertEquals(1, prompt.shown.size, "the Update options were shown once")
        assertEquals(before, prompt.requestsWhenShown, "nothing was sent to the server before the dialog")
    }

    @Test
    @DisplayName("Cancelled options stop the update")
    fun cancelledOptionsStopTheUpdate() {
        val history = history("gate-cancel")
        saveDate(history.between)
        val prompt = TestPrompt(ok = false)
        val before = requestCount()

        assertFalse(validate(history.root, prompt), "Cancel stops the update")

        assertEquals(1, prompt.shown.size)
        assertEquals(before, requestCount(), "no request reached the server")
        assertEquals("third\n", TestData.text(history.root.resolve(FILE), Charsets.UTF_8))
    }

    @Test
    @DisplayName("No saved date or tag updates without the options")
    fun noSavedDateOrTagUpdatesWithoutTheOptions() {
        val history = history("gate-none")
        val prompt = TestPrompt()

        assertTrue(validate(history.root, prompt))

        assertTrue(prompt.shown.isEmpty(), "no dialog")
        session.update(project.get(), history.root)
        assertEquals("third\n", TestData.text(history.root.resolve(FILE), Charsets.UTF_8))
    }

    @Test
    @DisplayName("Saved merge opens the options before the update")
    fun savedMergeOpensTheOptionsBeforeTheUpdate() {
        val root = checkout("gate-merge")
        CvsConfiguration.getInstance(project.get()).apply {
            MERGING_MODE = CvsConfiguration.MERGE_WITH_BRANCH; MERGE_WITH_BRANCH1_NAME = "start"
        }
        val prompt = TestPrompt()
        val before = requestCount()
        prompt.onShow = { prompt.requestsWhenShown = requestCount() }

        assertTrue(validate(root, prompt))

        assertEquals(1, prompt.shown.size, "the Update options were shown once")
        assertEquals(before, prompt.requestsWhenShown, "nothing was sent to the server before the dialog")
    }

    @Test
    @DisplayName("No saved merge updates without the options")
    fun noSavedMergeUpdatesWithoutTheOptions() {
        val root = checkout("gate-no-merge")
        CvsConfiguration.getInstance(project.get()).apply {
            MERGING_MODE = CvsConfiguration.DO_NOT_MERGE; MERGE_WITH_BRANCH1_NAME = "start"; MERGE_WITH_BRANCH2_NAME = "end"
        }
        val prompt = TestPrompt()

        assertTrue(validate(root, prompt))

        assertTrue(prompt.shown.isEmpty(), "no dialog")
    }

    @Test
    @DisplayName("Options shown by the IDE open once")
    fun optionsShownByTheIdeOpenOnce() {
        val root = checkout("gate-ide")
        // Any instant works: nothing is sent.
        saveDate(Instant.now())
        val prompt = TestPrompt(ideShows = true)

        assertTrue(validate(root, prompt))

        assertTrue(prompt.shown.isEmpty(), "the plugin opened no dialog of its own")
    }

    @Test
    @DisplayName("Saved date names the same instant on the server")
    fun savedDateNamesTheSameInstantOnTheServer() {
        val system = ZoneId.systemDefault()
        val systemOffset = system.rules.getOffset(Instant.now())
        val tokyo = ZoneId.of("Asia/Tokyo")
        val ide = if (tokyo.rules.getOffset(Instant.now()) == systemOffset) ZoneId.of("America/New_York") else tokyo
        val previous = TimeZone.getDefault()
        TimeZone.setDefault(TimeZone.getTimeZone(ide))
        try {
            val history = history("gate-utc")
            saveDate(history.between)
            val before = requestCount()

            session.update(project.get(), history.root)

            val utc = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss").withZone(ZoneOffset.UTC).format(history.between) + " UTC"
            val lines = session.server.requestLines().drop(before)
            val dates = lines.indices.filter { lines[it] == "Argument -D" }.map { lines[it + 1] }
            println("system $system, IDE $ide, sent $dates")
            assertEquals(listOf("Argument $utc"), dates.distinct(), "the -D argument is the picked instant in UTC")
            assertEquals("second\n", TestData.text(history.root.resolve(FILE), Charsets.UTF_8))
        } finally {
            TimeZone.setDefault(previous)
        }
    }
}
