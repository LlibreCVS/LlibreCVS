package by.devlab.cvs.branches

import by.devlab.cvs.CvsTestSession
import by.devlab.cvs.TestData
import by.devlab.cvs.branches.BranchFixtures.refreshed
import com.intellij.cvsSupport2.application.CvsEntriesManager
import com.intellij.cvsSupport2.cvshandlers.CommandCvsHandler
import com.intellij.cvsSupport2.cvsoperations.cvsLog.LogOperation
import com.intellij.cvsSupport2.cvsoperations.cvsMessages.CvsMessagesAdapter
import com.intellij.vcsUtil.VcsUtil
import com.intellij.openapi.progress.EmptyProgressIndicator
import com.intellij.openapi.progress.ProcessCanceledException
import com.intellij.openapi.progress.ProgressManager
import com.intellij.testFramework.junit5.TestApplication
import com.intellij.testFramework.junit5.fixture.projectFixture
import com.intellij.testFramework.junit5.fixture.tempPathFixture
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.RegisterExtension
import java.nio.file.Path

/**
 * Capability cvs-branches, requirement "Branch operations fail when no CVS command ran": the branch operations on a
 * root taken offline the way a cancelled login or Toggle Offline Mode takes it, against the throwaway server. Every
 * root of the test server shares one CVS root, so each test takes it offline only around the operation under test.
 */
@TestApplication
class OfflineRootTest {

    companion object {
        @JvmField
        @RegisterExtension
        val session = CvsTestSession()

        const val ONE = "one.txt"
        const val TWO = "dir/two.txt"
        const val LOADED_AT = 1_000L
    }

    private val project = projectFixture(tempPathFixture(), openAfterCreation = true)
    private val prompts = TestPrompts()

    @Test
    @DisplayName("Switch on an offline root reports it as failed")
    fun switchOnAnOfflineRootReportsItAsFailed() {
        val a = root("offline-switch", listOf("BR_FIX"))

        val report = offline(a) { BranchSwitcher(project.get(), prompts).switch(SwitchTarget.Branch("BR_FIX"), listOf(a)) }

        println(report?.text())
        assertTrue(report!!.switched.isEmpty(), "${report.switched}")
        assertEquals(listOf(a.fileName.toString()), report.failed.map { it.first })
        assertTrue("did not run" in report.failed.single().second, report.failed.single().second)
        // Scenario "Offline root is reported as offline" (capability error-reporting): the reason says what to do.
        val reason = report.failed.single().second
        for (part in listOf("the CVS root is in offline mode", "Toggle Offline Mode")) {
            assertTrue(part in reason, "Offline root is reported as offline: $reason")
        }
        assertFalse("login failed" in reason, "Offline root is reported as offline: $reason")
        for (file in session.workingFiles(a)) assertEquals("", session.stickyTag(file), "sticky tag of $file")
    }

    @Test
    @DisplayName("New branch on an offline root adds no branch")
    fun newBranchOnAnOfflineRootAddsNoBranch() {
        val a = root("offline-new", listOf("BR_FIX"))
        prompts.newBranch = NewBranchRequest("BR_NEW", switch = false)

        val report = offline(a) { BranchCreator(project.get(), prompts).create(listOf(a)) }

        println(report?.text())
        assertTrue(report!!.switched.isEmpty(), "${report.switched}")
        assertTrue("did not run" in report.failed.single().second, report.failed.single().second)
        assertFalse("BR_NEW" in BranchListService.getInstance(project.get()).list(a)!!.branches)
        assertNull(session.tagOf("${a.fileName}/$ONE", "BR_NEW"))
    }

    @Test
    @DisplayName("Branch list refresh on an offline root keeps the old list")
    fun branchListRefreshOnAnOfflineRootKeepsTheOldList() {
        val a = root("offline-list", listOf("BR_FIX"))
        val lists = BranchListService.getInstance(project.get())

        offline(a) {
            lists.load(listOf(a))
            lists.awaitLoad()
        }

        assertEquals(listOf("BR_FIX"), lists.list(a)!!.branches)
        assertEquals(LOADED_AT, lists.list(a)!!.loadedAt)
        val error = lists.error(a)
        assertNotNull(error)
        assertTrue("did not run" in error!!, error)
    }

    @Test
    @DisplayName("Branch list refresh failure offers Retry")
    fun branchListRefreshFailureOffersRetry() {
        val a = root("offline-retry", listOf("BR_FIX"))
        val lists = BranchListService.getInstance(project.get())

        val (_, notification) = BranchFixtures.notified(project.get()) {
            offline(a) {
                lists.load(listOf(a))
                lists.awaitLoad()
            }
        }
        assertEquals(listOf("Retry"), notification.actions.map { it.templateText })

        // The root is online again: Retry loads its list and closes the notification.
        BranchFixtures.click(notification, "Retry")
        lists.awaitLoad()
        assertTrue(notification.isExpired, "the notification stays open")
        assertNull(lists.error(a))
        assertTrue(lists.list(a)!!.loadedAt != LOADED_AT, "the list was not loaded again")

        // A second use of the same Retry does nothing.
        lists.set(a, listOf("BR_FIX"), LOADED_AT)
        BranchFixtures.click(notification, "Retry")
        lists.awaitLoad()
        assertEquals(LOADED_AT, lists.list(a)!!.loadedAt)
    }
    @Test
    @DisplayName("Complete Merge on an offline root keeps the merge")
    fun completeMergeOnAnOfflineRootKeepsTheMerge() {
        val a = root("offline-complete", listOf("BR_FIX"))
        val service = MergeService.getInstance(project.get())
        val merge = MergeService.UnfinishedMerge("BR_FIX", "TRUNK", emptyMap(), mapOf(ONE to "1.1"), committed = true)
        service.record(a, merge)

        val report = offline(a) { service.complete(a) }

        println(report?.text())
        val error = report!!.failed.single().second
        assertTrue("did not run" in error, error)
        assertFalse("moved by another merge" in error, error)
        assertEquals(merge, service.unfinished(a))
    }

    @Test
    @DisplayName("Cancelled CVS command ends the operation")
    fun cancelledCvsCommandEndsTheOperation() {
        val a = root("offline-cancel", listOf("BR_FIX"))
        val indicator = EmptyProgressIndicator()
        val handler = CommandCvsHandler("Read log", LogOperation(listOf(VcsUtil.getFilePath(a.toFile(), true))), true)
        // The user cancels while the command runs (an indicator cancelled earlier is reset when the run starts it).
        handler.addCvsListener(object : CvsMessagesAdapter() {
            override fun commandStarted(command: String) = indicator.cancel()
        })

        assertThrows(ProcessCanceledException::class.java) {
            ProgressManager.getInstance().runProcess<String?>({ CvsRunner.run(project.get(), handler) }, indicator)
        }
    }

    /** Runs [action] with [root]'s CVS root offline, then takes it back online. */
    private fun <T> offline(root: Path, action: () -> T): T {
        val settings = CvsEntriesManager.getInstance().getCvsConnectionSettingsFor(BranchFixtures.virtualFile(root))
        settings.setOffline(true)
        try {
            return action()
        } finally {
            settings.setOffline(false)
        }
    }

    /** Module [module] with [ONE] and [TWO], [branches] made on it, checked out as alice, its list remembered. */
    private fun root(module: String, branches: List<String>): Path {
        val seed = session.newDirectory("$module-seed")
        TestData.write(seed.resolve(ONE), "one\n".toByteArray())
        TestData.write(seed.resolve(TWO), "two\n".toByteArray())
        session.importModule("alice", seed, module)
        branches.forEach { session.branch(module, it) }
        val root = session.checkout("alice", module, session.newDirectory("$module-wc"))
        session.mapToCvs(project.get(), root)
        refreshed(project.get())
        BranchListService.getInstance(project.get()).set(root, branches, LOADED_AT)
        return root
    }
}
