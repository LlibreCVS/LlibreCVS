package by.devlab.cvs.update

import by.devlab.cvs.CvsTestSession
import by.devlab.cvs.CvsTestSession.UpdateOptions
import by.devlab.cvs.TestData
import by.devlab.cvs.branches.BranchFixtures
import by.devlab.cvs.branches.CancellingIndicator
import by.devlab.cvs.branches.BranchFixtures.refreshed
import by.devlab.cvs.branches.BranchKind
import by.devlab.cvs.branches.BranchState
import by.devlab.cvs.branches.BranchSwitcher
import by.devlab.cvs.branches.MergeService
import by.devlab.cvs.branches.ReportAction
import by.devlab.cvs.branches.SwitchChoice
import by.devlab.cvs.branches.SwitchTarget
import by.devlab.cvs.branches.TestPrompts
import by.devlab.cvs.branches.runCancellable
import com.intellij.testFramework.junit5.TestApplication
import com.intellij.testFramework.junit5.fixture.projectFixture
import com.intellij.testFramework.junit5.fixture.tempPathFixture
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.RegisterExtension
import java.nio.file.Files
import java.nio.file.Path

/**
 * Capability changeset-update, requirement "The working copy gets the trunk state of the changeset" (design decisions
 * 7, 8, 9, 10, 18): [BranchSwitcher] with [SwitchTarget.Date] over modules checked out from the throwaway server.
 */
@TestApplication
class UpdateToChangesetTest {

    companion object {
        @JvmField
        @RegisterExtension
        val session = CvsTestSession()

        const val ONE = "one.txt"
        const val TWO = "dir/two.txt"
        const val NEW = "new.txt"

        /** Longer than a CVS date's resolution (one second), so that commits fall in different seconds. */
        const val PAUSE = 1_100L
    }

    private val project = projectFixture(tempPathFixture(), openAfterCreation = true)
    private val prompts = TestPrompts()

    // Review focus: update -D restores a file removed after the changeset from the Attic.
    @Test
    @DisplayName("Selected changeset present and later commits absent")
    fun selectedChangesetPresentAndLaterCommitsAbsent() {
        val root = root("present")
        edit(root, ONE, "one, changeset\n", "the changeset")
        Thread.sleep(PAUSE)
        edit(root, ONE, "one, later\n", "a later edit")
        add(root, NEW, "new, later\n", "a later file")
        session.removeAndCommit(project.get(), root.resolve(TWO), "a later removal")

        val report = switcher().switch(SwitchTarget.Date(cutoff(root, "the changeset")), listOf(root))

        println(report?.text())
        scenario("Selected changeset present and later commits absent") {
            assertEquals("one, changeset\n", text(root, ONE))
            assertFalse(Files.exists(root.resolve(NEW)), "the later-added file is gone")
            assertEquals("two\n", text(root, TWO), "the later-removed file is back")
            assertEquals(listOf(root.fileName.toString()), report!!.switched)
        }
    }

    @Test
    @DisplayName("Changeset spread over several seconds is included whole")
    fun changesetSpreadOverSeveralSecondsIsIncludedWhole() {
        val root = root("spread")
        edit(root, ONE, "one, changeset\n", "the changeset")
        Thread.sleep(PAUSE)
        edit(root, TWO, "two, changeset\n", "the changeset")
        Thread.sleep(PAUSE)
        edit(root, ONE, "one, later\n", "a later edit")
        val changeset = changeset(root, "the changeset")
        assertEquals(2, changeset.fileRevisions.size, "one changeset over two seconds")

        switcher().switch(SwitchTarget.Date(ChangesetCutoff.of(changeset)), listOf(root))

        assertEquals("one, changeset\n", text(root, ONE))
        assertEquals("two, changeset\n", text(root, TWO))
    }

    @Test
    @DisplayName("Updated copy is sticky on the date")
    fun updatedCopyIsStickyOnTheDate() {
        val root = root("sticky")
        edit(root, ONE, "one, changeset\n", "the changeset")
        Thread.sleep(PAUSE)
        edit(root, ONE, "one, later\n", "a later edit")
        val cutoff = cutoff(root, "the changeset")

        switcher().switch(SwitchTarget.Date(cutoff), listOf(root))

        // The indicator shows the cut-off as the dialog names it: in the IDE's time zone, the UTC value in the tooltip.
        val state = BranchState.read(root)
        assertEquals(BranchState(BranchKind.DATE, cutoff.localText, cutoff.utcText.removeSuffix(" UTC")), state)
        val indicator = refreshed(project.get()).indicator(BranchFixtures.virtualFile(root.resolve(ONE)))
        assertEquals("${cutoff.localText} (date)", indicator?.text)

        switcher().switch(SwitchTarget.Trunk, listOf(root))

        assertEquals(BranchState.TRUNK, BranchState.read(root))
        assertEquals("one, later\n", text(root, ONE))
    }

    // Design decision 17: only the changes inside the chosen folder are confirmed.
    @Test
    @DisplayName("Folder scope leaves other files unchanged")
    fun folderScopeLeavesOtherFilesUnchanged() {
        val root = root("folder")
        edit(root, TWO, "two, changeset\n", "the changeset")
        Thread.sleep(PAUSE)
        edit(root, TWO, "two, later\n", "a later edit")
        edit(root, ONE, "one, later\n", "a later edit outside")
        val outsideRevision = session.revision(root.resolve(ONE))
        TestData.edit(root.resolve(ONE), "one, alice's edit\n".toByteArray())

        val report = switcher().switch(SwitchTarget.Date(cutoff(root, "the changeset")), listOf(root.resolve("dir")))

        println(report?.text())
        scenario("Folder scope leaves other files unchanged") {
            assertEquals("two, changeset\n", text(root, TWO))
            assertEquals(outsideRevision, session.revision(root.resolve(ONE)), "the file outside keeps its latest revision")
            assertEquals("one, alice's edit\n", text(root, ONE), "the file outside keeps its uncommitted edit")
            assertEquals(emptyList<String>(), prompts.asked, "the edit outside the folder is not asked about")
            assertEquals(BranchState.TRUNK, BranchState.read(root))
            assertEquals(listOf("${root.fileName}/dir"), report!!.switched)
        }
    }

    // Review focus: a removal's (dead) revision time counts for the cut-off, and the file is absent afterwards.
    @Test
    @DisplayName("File removed in the changeset is absent")
    fun fileRemovedInTheChangesetIsAbsent() {
        val root = root("removed")
        session.removeAndCommit(project.get(), root.resolve(TWO), "the changeset")
        Thread.sleep(PAUSE)
        edit(root, ONE, "one, later\n", "a later edit")
        val changeset = changeset(root, "the changeset")
        assertTrue(changeset.fileRevisions.single().removal(), "the changeset is the removal")

        switcher().switch(SwitchTarget.Date(ChangesetCutoff.of(changeset)), listOf(root))

        assertFalse(Files.exists(root.resolve(TWO)), "the file removed in the changeset is absent")
        assertEquals("one\n", text(root, ONE))
    }

    // Review focus, design decision 18: update -D without -r replaces a file's branch tag with the date.
    @Test
    @DisplayName("File sticky on a branch ends at its trunk state")
    fun fileStickyOnABranchInATrunkRootEndsAtItsTrunkState() {
        val root = root("branchfile")
        val module = root.fileName.toString()
        session.branch(module, "BR_SIDE")
        val bob = session.checkout("bob", module, session.newDirectory("$module-bob"), tag = "BR_SIDE")
        session.mapToCvs(project.get(), bob)
        TestData.edit(bob.resolve(ONE), "one on the branch\n".toByteArray())
        session.commit(project.get(), listOf(bob.resolve(ONE)), "bob on the branch")
        edit(root, ONE, "one, changeset\n", "the changeset")
        Thread.sleep(PAUSE)
        edit(root, ONE, "one, later\n", "a later edit")
        session.updateWith(project.get(), root.resolve(ONE), UpdateOptions(branch = "BR_SIDE"))
        assertEquals("BR_SIDE", session.stickyTag(root.resolve(ONE)))

        switcher().switch(SwitchTarget.Date(cutoff(root, "the changeset")), listOf(root))

        assertEquals("one, changeset\n", text(root, ONE))
        assertEquals("", session.stickyTag(root.resolve(ONE)), "no branch tag is left on the file")
    }

    @Test
    @DisplayName("Declined uncommitted changes confirmation changes nothing")
    fun declinedUncommittedChangesConfirmationChangesNothing() {
        val root = root("declined")
        edit(root, ONE, "one, changeset\n", "the changeset")
        Thread.sleep(PAUSE)
        edit(root, TWO, "two, later\n", "a later edit")
        TestData.edit(root.resolve(ONE), "one, alice's edit\n".toByteArray())
        prompts.confirmSwitch = SwitchChoice.CANCEL
        val requestsBefore = session.server.requestLines().size

        val report = switcher().switch(SwitchTarget.Date(cutoff(root, "the changeset")), listOf(root))

        val date = cutoff(root, "the changeset").localText
        assertEquals(listOf("update to the trunk as of $date: {${root.fileName}=1}"), prompts.asked)
        assertEquals(null, report)
        assertEquals("one, alice's edit\n", text(root, ONE))
        assertEquals("two, later\n", text(root, TWO))
        assertEquals(BranchState.TRUNK, BranchState.read(root))
        assertTrue(session.server.requestLines().drop(requestsBefore).none { it == "Argument -D" }, "no update ran")
    }

    @Test
    @DisplayName("Shelved edits come back after the update")
    fun shelvedEditsComeBackAfterTheUpdate() {
        val root = root("shelved")
        val lines = (2..6).map { "line $it" }
        edit(root, TWO, (listOf("line 1, changeset") + lines).joinToString("\n", postfix = "\n"), "the changeset")
        Thread.sleep(PAUSE)
        edit(root, TWO, (listOf("line 1, later") + lines).joinToString("\n", postfix = "\n"), "a later edit")
        TestData.edit(root.resolve(TWO), (listOf("line 1, later") + lines.dropLast(1) + "line 6, alice's edit").joinToString("\n", postfix = "\n").toByteArray())
        TestData.edit(root.resolve(ONE), "one, alice's edit\n".toByteArray())
        val outsideTime = Files.getLastModifiedTime(root.resolve(ONE))
        prompts.confirmSwitch = SwitchChoice.SHELVE_AND_SWITCH
        val cutoff = cutoff(root, "the changeset")

        val report = switcher().switch(SwitchTarget.Date(cutoff), listOf(root.resolve("dir")))

        println(report?.text())
        assertEquals((listOf("line 1, changeset") + lines.dropLast(1) + "line 6, alice's edit").joinToString("\n", postfix = "\n"), text(root, TWO))
        assertEquals("one, alice's edit\n", text(root, ONE))
        assertEquals(outsideTime, Files.getLastModifiedTime(root.resolve(ONE)), "the file outside the folder is never reverted")
        assertEquals(listOf("Shelved as 'LibreCVS: before update to the trunk as of ${cutoff.localText}': restored"), report!!.notes)
    }

    @Test
    @DisplayName("Root with an unfinished merge is skipped")
    fun rootWithAnUnfinishedMergeIsSkipped() {
        val a = root("merge-a")
        val b = root("merge-b")
        recordMerge(a)
        edit(b, ONE, "one, changeset\n", "the changeset")
        Thread.sleep(PAUSE)
        edit(b, ONE, "one, later\n", "a later edit")

        val report = switcher().switch(SwitchTarget.Date(cutoff(b, "the changeset")), listOf(a, b))

        println(report?.text())
        assertEquals(listOf(a.fileName.toString() to "unfinished merge of BR_FIX"), report!!.skipped)
        assertEquals(listOf(b.fileName.toString()), report.switched)
        assertEquals(BranchState.TRUNK, BranchState.read(a))
        assertEquals("one, changeset\n", text(b, ONE))
    }

    // Design decision 17: a folder is checked by its root's unfinished merge.
    @Test
    @DisplayName("Folder of a root with an unfinished merge is skipped; Failed update offers no Back to Trunk")
    fun folderOfARootWithAnUnfinishedMergeIsSkipped() {
        val root = root("merge-folder")
        edit(root, TWO, "two, changeset\n", "the changeset")
        Thread.sleep(PAUSE)
        edit(root, TWO, "two, later\n", "a later edit")
        recordMerge(root)
        val cutoff = cutoff(root, "the changeset")

        val (report, notification) = BranchFixtures.notified(project.get()) {
            switcher().switch(SwitchTarget.Date(cutoff), listOf(root.resolve("dir")))
        }

        assertEquals(listOf("${root.fileName}/dir" to "unfinished merge of BR_FIX"), report!!.skipped)
        assertEquals("two, later\n", text(root, TWO))
        // Nothing was updated: no way back is offered, only the merge that blocked the update.
        assertEquals(listOf<ReportAction>(ReportAction.ShowMerge), report.actions)
        assertEquals(listOf("Show Merge"), notification.actions.map { it.templateText })
    }

    @Test
    @DisplayName("One notification reports the update; Update report offers Back to Trunk")
    fun oneNotificationReportsTheUpdate() {
        val a = root("report-a")
        val b = root("report-b")
        edit(a, ONE, "one, changeset\n", "the changeset")
        val cutoff = cutoff(a, "the changeset")

        val (report, notification) = BranchFixtures.notified(project.get()) {
            switcher().switch(SwitchTarget.Date(cutoff), listOf(a, b))
        }

        println("${notification.title}\n${notification.content}")
        assertEquals(listOf(a.fileName.toString(), b.fileName.toString()), report!!.switched)
        assertEquals("Update to ${cutoff.localText}", notification.title)
        assertTrue(notification.content.contains("Updated: ${a.fileName}, ${b.fileName}"), notification.content)
        assertEquals(listOf<ReportAction>(ReportAction.BackToTrunk(listOf(a, b))), report.actions)
        assertEquals(listOf("Back to Trunk"), notification.actions.map { it.templateText })
    }

    @Test
    @DisplayName("Back to Trunk brings the updated roots back")
    fun backToTrunkBringsTheUpdatedRootsBack() {
        val a = root("back-a")
        val b = root("back-b")
        edit(a, ONE, "one, changeset\n", "the changeset")
        Thread.sleep(PAUSE)
        edit(a, ONE, "one, later\n", "a later edit")
        edit(b, ONE, "one, later\n", "a later edit")
        val cutoff = cutoff(a, "the changeset")
        val (_, update) = BranchFixtures.notified(project.get()) { switcher().switch(SwitchTarget.Date(cutoff), listOf(a, b)) }
        assertEquals("one, changeset\n", text(a, ONE))

        val (_, back) = BranchFixtures.notified(project.get()) { BranchFixtures.click(update, "Back to Trunk") }

        val shown = "${back.title}\n${back.content}"
        println(shown)
        for (root in listOf(a, b)) {
            assertEquals(BranchState.TRUNK, BranchState.read(root))
            assertEquals("one, later\n", text(root, ONE))
        }
        assertTrue(shown.contains("Switched: ${a.fileName}, ${b.fileName}"), shown)
        assertTrue(update.isExpired, "the update report is closed")
    }

    @Test
    @DisplayName("Back to Trunk after a folder update")
    fun backToTrunkAfterAFolderUpdate() {
        val root = root("back-folder")
        edit(root, TWO, "two, changeset\n", "the changeset")
        Thread.sleep(PAUSE)
        edit(root, TWO, "two, later\n", "a later edit")
        val cutoff = cutoff(root, "the changeset")
        val (report, update) = BranchFixtures.notified(project.get()) {
            switcher().switch(SwitchTarget.Date(cutoff), listOf(root.resolve("dir")))
        }
        assertEquals("two, changeset\n", text(root, TWO))
        assertEquals(BranchKind.DATE, BranchState.read(root.resolve("dir")).kind)
        assertEquals(listOf<ReportAction>(ReportAction.BackToTrunk(listOf(root))), report!!.actions)

        BranchFixtures.notified(project.get()) { BranchFixtures.click(update, "Back to Trunk") }

        assertEquals(BranchState.TRUNK, BranchState.read(root))
        assertEquals(BranchState.TRUNK, BranchState.read(root.resolve("dir")), "no sticky date is left on the folder")
        assertEquals("two, later\n", text(root, TWO))
    }

    // Review focus, design decision 12: a root that turned out to be on a tag or a branch at run time is skipped, not updated.
    @Test
    @DisplayName("Root that left the trunk is skipped")
    fun rootThatLeftTheTrunkIsSkipped() {
        val tagged = root("tagged")
        val branched = root("branched")
        val taggedModule = tagged.fileName.toString()
        val branchedModule = branched.fileName.toString()
        edit(tagged, ONE, "one, changeset\n", "the changeset")
        val cutoff = cutoff(tagged, "the changeset")
        session.tag(taggedModule, "RELEASE_1", "HEAD")
        session.updateWith(project.get(), tagged, UpdateOptions(branch = "RELEASE_1"))
        session.branch(branchedModule, "BR_SIDE")
        session.updateWith(project.get(), branched, UpdateOptions(branch = "BR_SIDE"))

        val report = switcher().switch(SwitchTarget.Date(cutoff), listOf(tagged, branched))

        println(report?.text())
        scenario("Root that left the trunk is skipped (tag)") {
            assertEquals(taggedModule to "on tag RELEASE_1", report!!.skipped.single { it.first == taggedModule })
            assertEquals(BranchState(BranchKind.TAG, "RELEASE_1"), BranchState.read(tagged))
        }
        scenario("Root that left the trunk is skipped (branch)") {
            assertEquals(branchedModule to "on branch BR_SIDE", report!!.skipped.single { it.first == branchedModule })
            assertEquals(BranchState(BranchKind.BRANCH, "BR_SIDE"), BranchState.read(branched))
        }
        scenario("Root that left the trunk is skipped") {
            assertEquals(listOf(taggedModule, branchedModule), report!!.skipped.map { it.first }, "both roots and nothing else")
        }
    }

    @Test
    @DisplayName("Cancelled update is reported; Update to This Changeset cancelled")
    fun updateToThisChangesetCancelled() {
        val a = root("cancel-a")
        val b = root("cancel-b")
        edit(a, ONE, "one, changeset\n", "the changeset")
        Thread.sleep(PAUSE)
        edit(a, ONE, "one, later\n", "a later edit")
        edit(b, ONE, "one, later\n", "a later edit")
        val cutoff = cutoff(a, "the changeset")

        val (report, _) = BranchFixtures.notified(project.get()) {
            runCancellable(CancellingIndicator.onFileOf(a)) { switcher().switch(SwitchTarget.Date(cutoff), listOf(a, b)) }
        }

        println(report?.text())
        assertEquals(BranchState.TRUNK, BranchState.read(b))
        assertEquals("one, later\n", text(b, ONE))
        assertEquals(
            listOf(a.fileName.toString() to BranchSwitcher.PARTLY_UPDATED),
            report!!.cancelled,
        )
        assertEquals(listOf(b.fileName.toString() to "cancelled"), report.skipped)
        assertEquals(emptyList<String>(), report.switched)
    }

    private fun recordMerge(root: Path) = MergeService.getInstance(project.get()).record(
        root, MergeService.UnfinishedMerge("BR_FIX", MergeService.TRUNK, mapOf(ONE to "1.1"), emptyMap()),
    )

    private fun switcher() = BranchSwitcher(project.get(), prompts)

    /** Module `<prefix>-m` with [ONE] and [TWO] (`one\n`, `two\n`), checked out as alice and mapped to CVS. */
    private fun root(prefix: String): Path {
        val module = "$prefix-m"
        val seed = session.newDirectory("$module-seed")
        TestData.write(seed.resolve(ONE), "one\n".toByteArray())
        TestData.write(seed.resolve(TWO), "two\n".toByteArray())
        session.importModule("alice", seed, module)
        val root = session.checkout("alice", module, session.newDirectory("$prefix-wc"))
        session.mapToCvs(project.get(), root)
        refreshed(project.get())
        // The import's own revisions must lie in an earlier second than the first commit of the test.
        Thread.sleep(PAUSE)
        return root
    }

    private fun edit(root: Path, file: String, content: String, message: String) {
        TestData.edit(root.resolve(file), content.toByteArray())
        session.commit(project.get(), listOf(root.resolve(file)), message)
    }

    private fun add(root: Path, file: String, content: String, message: String) {
        TestData.write(root.resolve(file), content.toByteArray())
        BranchFixtures.virtualFile(root).refresh(false, true)
        session.add(project.get(), root.resolve(file))
        session.commit(project.get(), listOf(root.resolve(file)), message)
    }

    private fun changeset(root: Path, message: String) =
        session.changesets(project.get(), root).single { it.comment.trim() == message }

    private fun cutoff(root: Path, message: String) = ChangesetCutoff.of(changeset(root, message))

    private fun text(root: Path, file: String) = TestData.text(root.resolve(file), Charsets.UTF_8)

    /** Runs the checks of [name], naming that scenario in any failure (test-diet-changesets design decision 5). */
    private fun scenario(name: String, checks: () -> Unit) {
        try {
            checks()
        } catch (e: Throwable) {
            throw AssertionError("$name: ${e.message}", e)
        }
    }
}
