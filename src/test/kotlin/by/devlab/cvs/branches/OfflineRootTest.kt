package by.devlab.cvs.branches

import by.devlab.cvs.CvsTestSession
import by.devlab.cvs.TestData
import by.devlab.cvs.branches.BranchFixtures.refreshed
import by.devlab.cvs.errors.CvsErrorDialogs
import by.devlab.cvs.errors.CvsErrorPresenter
import by.devlab.cvs.errors.OfflineRoots
import com.intellij.cvsSupport2.CvsResultEx
import com.intellij.cvsSupport2.CvsStatusEnvironment
import com.intellij.cvsSupport2.CvsVcs2
import com.intellij.cvsSupport2.checkinProject.CvsRollbackEnvironment
import com.intellij.cvsSupport2.config.CvsConfiguration
import com.intellij.cvsSupport2.cvsExecution.CvsOperationExecutor
import com.intellij.cvsSupport2.cvsExecution.CvsOperationExecutorCallback
import com.intellij.cvsSupport2.cvshandlers.CvsHandler
import com.intellij.cvsSupport2.cvsoperations.cvsTagOrBranch.TagsHelper
import com.intellij.cvsSupport2.history.CvsHistoryProvider
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.cvsIntegration.CvsResult
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.ui.TestDialog
import com.intellij.openapi.ui.TestDialogManager
import com.intellij.openapi.vcs.FilePath
import com.intellij.cvsSupport2.CvsUpdateEnvironment
import com.intellij.cvsSupport2.checkinProject.CvsCheckinEnvironment
import com.intellij.cvsSupport2.errorHandling.CvsException
import com.intellij.openapi.util.Ref
import com.intellij.openapi.vcs.VcsException
import com.intellij.openapi.vcs.changes.Change
import com.intellij.openapi.vcs.changes.CommitContext
import com.intellij.openapi.vcs.changes.CurrentContentRevision
import com.intellij.openapi.vcs.update.UpdatedFiles
import com.intellij.cvsSupport2.application.CvsEntriesManager
import com.intellij.cvsSupport2.cvshandlers.CommandCvsHandler
import com.intellij.cvsSupport2.cvsoperations.cvsLog.LogOperation
import com.intellij.cvsSupport2.cvsoperations.cvsMessages.CvsMessagesAdapter
import com.intellij.cvsSupport2.cvsstatuses.CvsRepositoryContentVerifier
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
import java.nio.file.Files
import java.nio.file.Path

/**
 * Capability cvs-branches, requirement "Branch operations fail when no CVS command ran", and capability error-reporting,
 * the requirements about a CVS root in offline mode: the branch operations and the stock CVS commands on a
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

    @Test
    @DisplayName("Update on an offline root reports it as offline")
    fun updateOnAnOfflineRootReportsItAsOffline() {
        val a = root("offline-update", emptyList())
        commitNewerOne("offline-update")

        val errors = offline(a) { update(a) }

        assertEquals(listOf(CvsErrorPresenter.OFFLINE), errors.map { it.message })
        assertEquals(rootOf(a), (errors.single() as CvsException).cvsRoot)
        assertEquals("1.1.1.1", session.revision(a.resolve(ONE)))
    }

    @Test
    @DisplayName("Update on an online root reports no offline error")
    fun updateOnAnOnlineRootReportsNoOfflineError() {
        val a = root("online-update", emptyList())
        commitNewerOne("online-update")

        val errors = update(a)

        assertEquals(emptyList<String>(), errors.map { it.message })
        assertEquals("1.2", session.revision(a.resolve(ONE)))
    }

    @Test
    @DisplayName("Commit on an offline root reports it as offline")
    fun commitOnAnOfflineRootReportsItAsOffline() {
        val a = root("offline-commit", emptyList())
        TestData.edit(a.resolve(ONE), "one, alice\n".toByteArray())
        val change = Change(null, CurrentContentRevision(VcsUtil.getFilePath(BranchFixtures.virtualFile(a.resolve(ONE)))))

        val errors = offline(a) {
            CvsCheckinEnvironment(project.get()).commit(listOf(change), "alice", CommitContext(), mutableSetOf()).orEmpty()
        }

        assertEquals(listOf(CvsErrorPresenter.OFFLINE), errors.map { it.message })
        assertEquals(rootOf(a), (errors.single() as CvsException).cvsRoot)
        val fresh = session.checkout("bob", "offline-commit", session.newDirectory("offline-commit-fresh"))
        assertEquals("1.1.1.1", session.revision(fresh.resolve(ONE)))
    }

    @Test
    @DisplayName("Commit that prunes a directory reports no offline error")
    fun commitThatPrunesADirectoryReportsNoOfflineError() {
        val a = root("online-prune", emptyList())

        // The removal of its only file prunes dir, which then has no CVS root; the commit throws on any error.
        session.removeAndCommit(project.get(), a.resolve(TWO), "remove two")

        val fresh = session.checkout("bob", "online-prune", session.newDirectory("online-prune-fresh"))
        assertFalse(Files.exists(fresh.resolve(TWO)), "two.txt is still in the repository")
    }

    @Test
    @DisplayName("Verify on an offline root reports it as offline")
    fun verifyOnAnOfflineRootReportsItAsOffline() {
        val a = root("offline-verify", emptyList())
        val paths = arrayOf(VcsUtil.getFilePath(BranchFixtures.virtualFile(a)))

        val failure = offline(a) { CvsRepositoryContentVerifier.offlineFailure(paths) }

        assertEquals(CvsErrorPresenter.OFFLINE + " The existing baseline was not changed.", failure?.message)
    }

    @Test
    @DisplayName("Verify on online roots has no offline failure")
    fun verifyOnOnlineRootsHasNoOfflineFailure() {
        val a = root("online-verify", emptyList())

        assertNull(CvsRepositoryContentVerifier.offlineFailure(arrayOf(VcsUtil.getFilePath(BranchFixtures.virtualFile(a)))))
    }

    @Test
    @DisplayName("Create Tag on an offline root reports it as offline")
    fun createTagOnAnOfflineRootReportsItAsOffline() {
        val a = root("offline-tag", emptyList())

        val (result, dialogs) = withDialogs { offline(a) { run(tagHandler(a, "T_OFFLINE")) } }

        assertEquals(listOf(CvsErrorPresenter.OFFLINE), result.errors.map { it.message })
        // The stock action shows it the way it shows any of its errors: one "CVS Error" dialog (no tool window in tests).
        assertEquals(listOf(CvsErrorPresenter.OFFLINE), dialogs)
        assertEquals(rootOf(a), (result.errors.single() as CvsException).cvsRoot)
        assertNull(session.tagOf("offline-tag/$ONE", "T_OFFLINE"))
    }

    @Test
    @DisplayName("Check Status on an offline root reports it as offline")
    fun checkStatusOnAnOfflineRootReportsItAsOffline() {
        val a = root("offline-status", emptyList())

        val errors = offline(a) {
            CvsStatusEnvironment(project.get()).updateDirectories(
                arrayOf(path(a)), UpdatedFiles.create(), EmptyProgressIndicator(), Ref(),
            ).exceptions
        }

        assertEquals(listOf(CvsErrorPresenter.OFFLINE), errors.map { it.message })
    }

    @Test
    @DisplayName("Command on an online root reports no offline error")
    fun commandOnAnOnlineRootReportsNoOfflineError() {
        val a = root("online-tag", emptyList())

        val (result, _) = withDialogs { run(tagHandler(a, "T_ONLINE")) }

        assertEquals(emptyList<String>(), result.errors.map { it.message })
        assertEquals("1.1.1.1", session.tagOf("online-tag/$ONE", "T_ONLINE"))
    }

    @Test
    @DisplayName("Login that reported an error gets no offline error")
    fun loginThatReportedAnErrorGetsNoOfflineError() {
        val a = root("offline-login", emptyList())
        val settings = CvsEntriesManager.getInstance().getCvsConnectionSettingsFor(BranchFixtures.virtualFile(a))

        val (afterAnError, afterNone) = offline(a) {
            OfflineRoots.notStarted(listOf(settings), listOf(VcsException("x"))) to
                OfflineRoots.notStarted(listOf(settings), emptyList())
        }

        assertNull(afterAnError)
        assertEquals(CvsErrorPresenter.OFFLINE, afterNone?.message)
        assertEquals(rootOf(a), afterNone?.cvsRoot)
    }

    @Test
    @DisplayName("Annotate on an offline root reports it as offline")
    fun annotateOnAnOfflineRootReportsItAsOffline() {
        val a = root("offline-annotate", emptyList())

        val (failure, _) = withDialogs {
            offline(a) { assertThrows(VcsException::class.java) { session.annotate(project.get(), a.resolve(ONE)) } }
        }

        assertEquals(CvsErrorPresenter.OFFLINE, failure.message)
    }

    @Test
    @DisplayName("Tag chooser on an offline root reports it as offline")
    fun tagChooserOnAnOfflineRootReportsItAsOffline() {
        val a = root("offline-chooser", listOf("BR_FIX"))
        val chooserDialogs = mutableListOf<Pair<String, String>>()
        val defaultDialog = CvsErrorDialogs.showDialog
        CvsErrorDialogs.showDialog = { _, text, title -> chooserDialogs += title to text }

        val (_, otherDialogs) = try {
            withDialogs {
                offline(a) {
                    ApplicationManager.getApplication().invokeAndWait { TagsHelper.chooseBranch(listOf(path(a)), project.get()) }
                }
            }
        } finally {
            CvsErrorDialogs.showDialog = defaultDialog
        }

        assertEquals(listOf("Select Tag" to "Cannot load tags: " + CvsErrorPresenter.OFFLINE), chooserDialogs)
        assertEquals(emptyList<String>(), otherDialogs)
    }

    @Test
    @DisplayName("Revision content on an offline root reports it as offline")
    fun revisionContentOnAnOfflineRootReportsItAsOffline() {
        val a = root("offline-content", emptyList())
        val provider = checkNotNull(CvsVcs2.getInstance(project.get()).vcsHistoryProvider)
        val revision = provider.createSessionFor(path(a.resolve(ONE)))!!.revisionList.first()

        val (failure, _) = withDialogs { offline(a) { assertThrows(VcsException::class.java) { revision.loadContent() } } }

        assertEquals(CvsErrorPresenter.OFFLINE, failure.message)
    }

    @Test
    @DisplayName("Rollback restore on an offline root is a failure")
    fun rollbackRestoreOnAnOfflineRootIsAFailure() {
        val a = root("offline-restore", emptyList())
        val handler = CommandCvsHandler.createRestoreFilesHandler(
            arrayOf(path(a.resolve(ONE))), CvsConfiguration.getInstance(project.get()),
        )

        offline(a) { run(handler, quiet = true) }

        assertEquals(listOf(CvsErrorPresenter.OFFLINE), CvsRollbackEnvironment.restoreFailures(handler).map { it.message })
    }

    @Test
    @DisplayName("Quiet command on an offline root shows no dialog")
    fun quietCommandOnAnOfflineRootShowsNoDialog() {
        val a = root("offline-quiet", emptyList())

        val (result, dialogs) = withDialogs { offline(a) { run(tagHandler(a, "T_QUIET"), quiet = true) } }

        assertEquals(listOf(CvsErrorPresenter.OFFLINE), result.errors.map { it.message })
        assertEquals(emptyList<String>(), dialogs)
    }

    @Test
    @DisplayName("History on an offline root reports it as offline")
    fun historyOnAnOfflineRootReportsItAsOffline() {
        val a = root("offline-history", emptyList())
        val provider = checkNotNull(CvsVcs2.getInstance(project.get()).vcsHistoryProvider)

        val (failure, dialogs) = withDialogs {
            offline(a) { assertThrows(VcsException::class.java) { provider.createSessionFor(path(a.resolve(ONE))) } }
        }

        assertEquals(CvsErrorPresenter.OFFLINE, failure.message)
        assertEquals(emptyList<String>(), dialogs)
    }

    @Test
    @DisplayName("History on an online root lists the revisions")
    fun historyOnAnOnlineRootListsTheRevisions() {
        val a = root("online-history", emptyList())

        val revisions = session.history(project.get(), a.resolve(ONE))

        assertEquals(setOf("1.1", "1.1.1.1"), revisions.map { it.number }.toSet())
    }

    @Test
    @DisplayName("Verify failure of an offline root keeps the baseline text")
    fun verifyFailureOfAnOfflineRootKeepsTheBaselineText() {
        val a = root("offline-verify-failure", emptyList())
        val result = CvsResultEx().apply { addError(CvsException(CvsErrorPresenter.OFFLINE, rootOf(a))) }

        val failure = offline(a) { CvsRepositoryContentVerifier.failureOf(result, arrayOf(path(a))) }

        assertEquals(CvsErrorPresenter.OFFLINE + " The existing baseline was not changed.", failure?.message)
    }

    @Test
    @DisplayName("Verify failure of a login error on an offline root keeps that error")
    fun verifyFailureOfALoginErrorOnAnOfflineRootKeepsThatError() {
        val a = root("offline-verify-login", emptyList())
        // A cancelled password prompt takes the root offline and reports its own error.
        val result = CvsResultEx().apply { addError(CvsException("Authentication canceled", rootOf(a))) }

        val failure = offline(a) { CvsRepositoryContentVerifier.failureOf(result, arrayOf(path(a))) }

        assertTrue("Authentication canceled" in failure!!.message!!, failure.message)
        assertFalse(CvsErrorPresenter.OFFLINE in failure.message!!, failure.message)
    }

    @Test
    @DisplayName("History load that ends with only a warning reports it")
    fun historyLoadThatEndsWithOnlyAWarningReportsIt() {
        val warning = VcsException("cvs log: warning").apply { setIsWarning(true) }
        val error = VcsException("cvs log: error")
        val onlyAWarning = CvsResultEx().apply { addError(warning) }
        val warningThenError = CvsResultEx().apply { addError(warning); addError(error) }

        // No revision and only warnings: the first warning is the reason of the empty history.
        assertEquals(warning, CvsHistoryProvider.loadFailure(onlyAWarning, false))
        // Revisions came with the warning: the history is shown as before.
        assertNull(CvsHistoryProvider.loadFailure(onlyAWarning, true))
        // An error wins over a warning reported before it.
        assertEquals(error, CvsHistoryProvider.loadFailure(warningThenError, true))
    }

    /** The stock Create Tag command for [ONE] of [root]. */
    private fun tagHandler(root: Path, tag: String): CvsHandler =
        CommandCvsHandler.createTagHandler(arrayOf(path(root.resolve(ONE))), tag, false, false, false, project.get())

    /** Runs [handler] the way a stock action does (or a background one, when [quiet]) and gives its result. */
    private fun run(handler: CvsHandler, quiet: Boolean = false): CvsResult {
        val executor = CvsOperationExecutor(project.get())
        executor.setIsQuietOperation(quiet)
        executor.performActionSync(handler, CvsOperationExecutorCallback.EMPTY)
        return executor.result
    }

    /** The result of [action] and the texts of the platform dialogs (the executor's "CVS Error" among them) it opened. */
    private fun <T> withDialogs(action: () -> T): Pair<T, List<String>> {
        val shown = mutableListOf<String>()
        val previous = TestDialogManager.setTestDialog(TestDialog { shown += it; Messages.OK })
        try {
            return action() to shown
        } finally {
            TestDialogManager.setTestDialog(previous)
        }
    }

    private fun path(file: Path): FilePath = VcsUtil.getFilePath(BranchFixtures.virtualFile(file))

    /** The errors of the stock Update of [root], as the IDE receives them. */
    private fun update(root: Path): List<VcsException> = CvsUpdateEnvironment(project.get()).updateDirectories(
        arrayOf(VcsUtil.getFilePath(BranchFixtures.virtualFile(root))), UpdatedFiles.create(), EmptyProgressIndicator(), Ref(),
    ).exceptions

    /** Bob commits revision 1.2 of [ONE] of [module]. */
    private fun commitNewerOne(module: String) {
        val b = session.checkout("bob", module, session.newDirectory("$module-bob"))
        TestData.edit(b.resolve(ONE), "one, bob\n".toByteArray())
        BranchFixtures.virtualFile(b)
        session.commit(project.get(), listOf(b.resolve(ONE)), "bob")
    }

    private fun rootOf(root: Path): String =
        CvsEntriesManager.getInstance().getCvsConnectionSettingsFor(BranchFixtures.virtualFile(root)).cvsRootAsString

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
