package by.devlab.cvs.branches

import by.devlab.cvs.CvsTestSession
import by.devlab.cvs.TestData
import by.devlab.cvs.branches.BranchFixtures.refreshed
import by.devlab.cvs.branches.BranchFixtures.stillUpdating
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.vcs.CheckinProjectPanel
import com.intellij.openapi.vcs.changes.Change
import com.intellij.openapi.vcs.changes.CommitContext
import com.intellij.openapi.vcs.changes.CurrentContentRevision
import com.intellij.testFramework.junit5.TestApplication
import com.intellij.testFramework.junit5.fixture.projectFixture
import com.intellij.testFramework.junit5.fixture.tempPathFixture
import com.intellij.vcsUtil.VcsUtil
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.RegisterExtension
import java.lang.reflect.Proxy
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit

/**
 * Capability cvs-branch-merge, requirements "The merge point moves when the merge is committed" and "A root with an
 * unfinished merge is not switched" (design decisions 7, 9, 13, 14, 15): merges by [BranchMerger] against the
 * throwaway server, commits through the plugin's commit path followed by the handler [MergeCheckinHandlerFactory]
 * builds, rollbacks by deleting files and updating them back.
 */
@TestApplication
class MergeTrackingTest {

    companion object {
        @JvmField
        @RegisterExtension
        val session = CvsTestSession()

        const val ONE = "one.txt"
        const val TWO = "dir/two.txt"
        const val THREE = "newdir/three.txt"
    }

    private val project = projectFixture(tempPathFixture(), openAfterCreation = true)
    private val prompts = TestPrompts()

    // Code review: a merge that brings a new directory must still move its merge point.
    @Test
    @DisplayName("Merge point moves after the commit; Merge bringing a new directory moves the merge point")
    fun mergePointMovesAfterTheCommit() {
        val (a, _) = roots("moves", listOf("BR_FIX"))
        val bob = commit(a, "BR_FIX", ONE, "one\nfix\n")
        commit(a, "BR_FIX", TWO, "two\nfix\n", bob)
        TestData.write(bob.resolve(THREE), "three\n".toByteArray())
        session.add(project.get(), bob.resolve("newdir"), bob.resolve(THREE))
        session.commit(project.get(), listOf(bob.resolve(THREE)), "bob adds newdir/three.txt on BR_FIX")
        merger().merge(SwitchTarget.Branch("BR_FIX"), listOf(a))
        assertEquals("three\n", text(a, THREE), "[Merge bringing a new directory moves the merge point] $THREE merged")
        assertEquals(setOf(ONE, TWO, THREE), service().unfinished(a)!!.files.keys, "files of the unfinished merge")

        ideCommit(a.resolve(ONE), a.resolve(TWO), a.resolve(THREE))

        for (file in listOf(ONE, TWO)) {
            assertEquals(
                tag(a, file, "BR_FIX_MERGING_TRUNK"), tag(a, file, "BR_FIX_MERGED_TRUNK"),
                "[Merge point moves after the commit] MERGED of $file",
            )
        }
        assertEquals(
            tag(a, THREE, "BR_FIX_MERGING_TRUNK"), tag(a, THREE, "BR_FIX_MERGED_TRUNK"),
            "[Merge bringing a new directory moves the merge point] MERGED of $THREE",
        )
        assertNull(
            service().unfinished(a),
            "[Merge point moves after the commit; Merge bringing a new directory moves the merge point] unfinished merge",
        )
    }

    @Test
    @DisplayName("Merged files tracked while the change list is still updating")
    fun mergedFilesTrackedWhileTheChangeListIsStillUpdating() {
        val (a, _) = roots("lag", listOf("BR_FIX"))
        val bob = commit(a, "BR_FIX", ONE, "one\nfix\n")
        commit(a, "BR_FIX", TWO, "two\nfix\n", bob)

        val report = stillUpdating(project.get()) { merger().merge(SwitchTarget.Branch("BR_FIX"), listOf(a)) }

        println(report?.text())
        assertEquals(setOf(ONE, TWO), service().unfinished(a)?.files?.keys)
        assertTrue(report!!.text().contains("The change list was still updating"), report.text())
    }

    @Test
    @DisplayName("Partial commit keeps the merge unfinished")
    fun partialCommitKeepsTheMergeUnfinished() {
        val (a, _) = roots("partial", listOf("BR_FIX"))
        mergeBoth(a)

        ideCommit(a.resolve(ONE))

        assertNull(tag(a, ONE, "BR_FIX_MERGED_TRUNK"))
        val merge = checkNotNull(service().unfinished(a)) { "the merge must stay unfinished" }
        assertEquals(setOf(TWO), merge.files.keys)
        assertTrue(merge.committed)
    }

    @Test
    @DisplayName("Rolled-back merge is forgotten")
    fun rolledBackMergeIsForgotten() {
        val (a, _) = roots("rollback", listOf("BR_FIX"))
        mergeBoth(a)

        rollBack(a, ONE, TWO)
        service().refresh()

        assertNull(service().unfinished(a))
        assertNull(tag(a, ONE, "BR_FIX_MERGED_TRUNK"))
        assertNull(tag(a, TWO, "BR_FIX_MERGED_TRUNK"))
    }

    // Review focus: a rollback followed by a teammate's commit and an update must not look like a commit.
    @Test
    @DisplayName("Rollback and a newer revision do not move the merge point")
    fun rollbackAndANewerRevisionDoNotMoveTheMergePoint() {
        val (a, _) = roots("newer", listOf("BR_FIX"))
        mergeBoth(a)
        Files.delete(a.resolve(ONE))
        commit(a, null, ONE, "one\nbob on the trunk\n")
        session.updateWith(project.get(), a)
        assertEquals("one\nbob on the trunk\n", text(a, ONE))

        service().refresh()

        assertNull(tag(a, ONE, "BR_FIX_MERGED_TRUNK"))
        val merge = checkNotNull(service().unfinished(a)) { "the merge must stay unfinished" }
        assertTrue(ONE in merge.files, "one.txt is neither committed nor rolled back: ${merge.files}")
        assertFalse(merge.committed)
    }

    // Review focus: root keys of unfinished merges on Windows.
    @Test
    @DisplayName("Unfinished merge kept across restarts")
    fun unfinishedMergeKeptAcrossRestarts() {
        val root = Path.of("C:\\x\\module-a")
        val merge = MergeService.UnfinishedMerge("BR_FIX", "TRUNK", mapOf(ONE to "1.1", TWO to "1.2"), mapOf(ONE to "1.1.2.1"), true)
        val stored = MergeService(project.get())
        stored.record(root, merge)

        val reopened = MergeService(project.get())
        reopened.loadState(stored.state)

        assertEquals(merge, reopened.unfinished(Path.of("C:/x/module-a")))
    }

    @Test
    @DisplayName("Snapshot fixes what is merged; Repeated merge brings only new changes")
    fun snapshotFixesWhatIsMerged() {
        val (a, _) = roots("snapshot", listOf("BR_FIX"))
        val bob = commit(a, "BR_FIX", ONE, "one\nfirst fix\n")
        merger().merge(SwitchTarget.Branch("BR_FIX"), listOf(a))
        val snapshotOfTwo = tag(a, TWO, "BR_FIX_MERGING_TRUNK")
        commit(a, "BR_FIX", TWO, "two\nafter the snapshot\n", bob)
        ideCommit(a.resolve(ONE))
        assertEquals(
            snapshotOfTwo, tag(a, TWO, "BR_FIX_MERGED_TRUNK"),
            "[Snapshot fixes what is merged] MERGED marks the snapshot, not the branch head",
        )
        assertEquals(
            tag(a, ONE, "BR_FIX_MERGING_TRUNK"), tag(a, ONE, "BR_FIX_MERGED_TRUNK"),
            "[Repeated merge brings only new changes] the first merge is committed",
        )
        commit(a, "BR_FIX", ONE, "one\nfirst fix\nsecond fix\n", bob)

        val report = merger().merge(SwitchTarget.Branch("BR_FIX"), listOf(a))

        println(report?.text())
        assertEquals("two\nafter the snapshot\n", text(a, TWO), "[Snapshot fixes what is merged] $TWO from after the snapshot")
        assertEquals("one\nfirst fix\nsecond fix\n", text(a, ONE), "[Repeated merge brings only new changes] $ONE")
        assertEquals(emptyList<String>(), report!!.conflicts, "[Repeated merge brings only new changes] conflicts")
        assertEquals(
            setOf(ONE, TWO), service().unfinished(a)!!.files.keys,
            "[Snapshot fixes what is merged; Repeated merge brings only new changes] files of the second merge",
        )
    }

    // Decision 14: the shared snapshot moved by another merge before the commit.
    @Test
    @DisplayName("Snapshot moved by another merge keeps the merge point")
    fun snapshotMovedByAnotherMergeKeepsTheMergePoint() {
        val (a, _) = roots("moved", listOf("BR_FIX"))
        val bob = commit(a, "BR_FIX", ONE, "one\nfirst fix\n")
        merger().merge(SwitchTarget.Branch("BR_FIX"), listOf(a))
        commit(a, "BR_FIX", TWO, "two\nbob's next fix\n", bob)
        session.server.cvs("rtag", "-F", "-r", "BR_FIX", "BR_FIX_MERGING_TRUNK", module(a))

        val (_, notification) = BranchFixtures.notified(project.get()) { ideCommit(a.resolve(ONE)) }

        val text = "${notification.title}\n${notification.content}"
        println(text)
        assertNull(tag(a, ONE, "BR_FIX_MERGED_TRUNK"))
        assertTrue(text.contains("moved by another merge"), text)
    }

    @Test
    @DisplayName("Complete Merge moves the merge point")
    fun completeMergeMovesTheMergePoint() {
        val (a, _) = roots("complete", listOf("BR_FIX"))
        mergeBoth(a)

        val (report, notification) = BranchFixtures.notified(project.get()) { service().complete(a) }

        println("${notification.title}\n${notification.content}")
        for (file in listOf(ONE, TWO)) {
            assertEquals(tag(a, file, "BR_FIX_MERGING_TRUNK"), tag(a, file, "BR_FIX_MERGED_TRUNK"), "MERGED of $file")
        }
        assertNull(service().unfinished(a))
        assertEquals(listOf(module(a)), report!!.switched)
    }

    @Test
    @DisplayName("Forget Merge keeps the merge point")
    fun forgetMergeKeepsTheMergePoint() {
        val (a, _) = roots("forget", listOf("BR_FIX"))
        mergeBoth(a)

        val (report, notification) = BranchFixtures.notified(project.get()) { service().forget(a) }

        println("${notification.title}\n${notification.content}")
        assertNull(tag(a, ONE, "BR_FIX_MERGED_TRUNK"))
        assertNull(tag(a, TWO, "BR_FIX_MERGED_TRUNK"))
        assertNull(service().unfinished(a))
        assertEquals(listOf(module(a)), report!!.switched)
        assertEquals("one\nfix\n", text(a, ONE), "Forget Merge leaves the files as they are")
    }

    // Code review: a commit made after the root left the merge's target must not move the merge point.
    @Test
    @DisplayName("Commit on another branch does not move the merge point")
    fun commitOnAnotherBranchDoesNotMoveTheMergePoint() {
        val (a, _) = roots("elsewhere", listOf("BR_FIX", "BR_RELEASE"))
        mergeBoth(a)
        // Outside the plugin's switch (e.g. OpenCVS's Update dialog with a branch), the edits travel to BR_RELEASE.
        session.updateWith(project.get(), a, CvsTestSession.UpdateOptions(branch = "BR_RELEASE"))

        ideCommit(a.resolve(ONE), a.resolve(TWO))

        assertNull(tag(a, ONE, "BR_FIX_MERGED_TRUNK"))
        assertEquals(setOf(ONE, TWO), service().unfinished(a)!!.files.keys, "nothing reached the trunk")
    }

    // Code review, decision 15: New Branch… with the switch leaves a root with an unfinished merge where it is.
    @Test
    @DisplayName("Switch skips a root with an unfinished merge; New Branch with switch skips a root with an unfinished merge")
    fun switchSkipsARootWithAnUnfinishedMerge() {
        val (a, b) = roots("switch", listOf("BR_FIX", "BR_RELEASE"))
        commit(a, "BR_FIX", ONE, "one\nfix\n")
        merger().merge(SwitchTarget.Branch("BR_FIX"), listOf(a))

        val report = BranchSwitcher(project.get(), prompts).switch(SwitchTarget.Branch("BR_RELEASE"), listOf(a, b))

        println(report?.text())
        val switchSkips = "Switch skips a root with an unfinished merge"
        for (file in session.workingFiles(b)) assertEquals("BR_RELEASE", session.stickyTag(file), "[$switchSkips] sticky tag of $file")
        for (file in session.workingFiles(a)) assertEquals("", session.stickyTag(file), "[$switchSkips] sticky tag of $file")
        assertEquals("one\nfix\n", text(a, ONE), "[$switchSkips] merged $ONE")
        assertEquals(listOf(module(a) to "unfinished merge of BR_FIX"), report!!.skipped, "[$switchSkips] skipped roots")

        prompts.newBranch = NewBranchRequest("BR_NEW", switch = true)

        val created = BranchCreator(project.get(), prompts).create(listOf(a, b))

        println(created?.text())
        val newBranchSkips = "New Branch with switch skips a root with an unfinished merge"
        for (file in session.workingFiles(a)) assertEquals("", session.stickyTag(file), "[$newBranchSkips] sticky tag of $file")
        for (file in session.workingFiles(b)) assertEquals("BR_NEW", session.stickyTag(file), "[$newBranchSkips] sticky tag of $file")
        assertTrue(
            created!!.skipped.any { (root, reason) -> root == module(a) && "unfinished merge of BR_FIX" in reason },
            "[$newBranchSkips] ${created.text()}",
        )
    }

    /**
     * Requirement "A change-list update without the merge service is ignored": during a dynamic unload the project no
     * longer provides the plugin's light services, which a project proxy whose `getService` returns null stands for.
     */
    @Test
    @DisplayName("Change-list update while the merge service is unavailable")
    fun changeListUpdateWhileTheMergeServiceIsUnavailable() {
        val requested = mutableListOf<String>()
        val unloading = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(Project::class.java)) { _, method, _ ->
            requested += method.name
            when (method.name) {
                "isDisposed" -> false
                "hashCode" -> 0
                "equals" -> false
                "toString" -> "unloading project"
                else -> null
            }
        } as Project

        MergeChangeListListener(unloading).changeListUpdateDone()

        assertEquals(listOf("isDisposed", "getService"), requested)
    }

    private fun service()= MergeService.getInstance(project.get())

    private fun merger() = BranchMerger(project.get(), prompts)

    /** bob changes [ONE] and [TWO] on `BR_FIX`; the merge into [root] changes both. */
    private fun mergeBoth(root: Path) {
        val bob = commit(root, "BR_FIX", ONE, "one\nfix\n")
        commit(root, "BR_FIX", TWO, "two\nfix\n", bob)
        merger().merge(SwitchTarget.Branch("BR_FIX"), listOf(root))
        assertEquals(setOf(ONE, TWO), service().unfinished(root)!!.files.keys)
    }

    /**
     * Commits [files] the way the commit dialog does: the merge handler's `beforeCheckin`, the plugin's checkin
     * environment, then `checkinSuccessful`. The panel's selection is cleared before the success callback, as a
     * non-modal commit lets the user change it meanwhile (code review): the handler must use what was committed.
     */
    private fun ideCommit(vararg files: Path) {
        val selected = files.map { Change(null, CurrentContentRevision(VcsUtil.getFilePath(it.toFile(), false))) }.toMutableList()
        val handler = MergeCheckinHandlerFactory().createHandler(panel(project.get(), selected), CommitContext())
        // The commit dialog calls both on the UI thread.
        ApplicationManager.getApplication().invokeAndWait { handler.beforeCheckin() }
        session.commit(project.get(), files.toList(), "alice commits the merge")
        selected.clear()
        ApplicationManager.getApplication().invokeAndWait { handler.checkinSuccessful() }
        awaitIdle()
    }

    /** A commit dialog panel with [changes] selected (read at each call), CVS affected. */
    private fun panel(project: Project, changes: List<Change>): CheckinProjectPanel =
        Proxy.newProxyInstance(javaClass.classLoader, arrayOf(CheckinProjectPanel::class.java)) { _, method, _ ->
            when (method.name) {
                "getProject" -> project
                "vcsIsAffected" -> true
                "getSelectedChanges" -> changes.toList()
                "getFiles" -> changes.map { it.afterRevision!!.file.ioFile }
                "hashCode" -> 0
                "equals" -> false
                "toString" -> "test panel"
                else -> null
            }
        } as CheckinProjectPanel

    /** Rolls [files] of [root] back: deleted and updated again from the server. */
    private fun rollBack(root: Path, vararg files: String) {
        files.forEach { Files.delete(root.resolve(it)) }
        session.updateWith(project.get(), root)
        files.forEach { assertTrue(Files.exists(root.resolve(it)), "$it restored") }
    }

    private fun awaitIdle() {
        val operations = BranchOperations.getInstance(project.get())
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(120)
        while (operations.isRunning) {
            check(System.nanoTime() < deadline) { "the branch operation did not finish" }
            Thread.sleep(50)
        }
    }

    private fun tag(root: Path, file: String, tag: String): String? = session.tagOf("${module(root)}/$file", tag)

    private fun module(root: Path): String = root.fileName.toString()

    private fun text(root: Path, file: String): String = TestData.text(root.resolve(file), Charsets.UTF_8)

    /** Two modules `<prefix>-a` and `<prefix>-b` with [ONE] and [TWO], [branches] on both, checked out as alice. */
    private fun roots(prefix: String, branches: List<String>): Pair<Path, Path> {
        session.useEncoding(Charsets.UTF_8)
        val parent = session.newDirectory("$prefix-wc")
        val roots = listOf("$prefix-a", "$prefix-b").map { module ->
            val seed = session.newDirectory("$module-seed")
            TestData.write(seed.resolve(ONE), "one\n".toByteArray())
            TestData.write(seed.resolve(TWO), "two\n".toByteArray())
            session.importModule("alice", seed, module)
            branches.forEach { session.branch(module, it) }
            session.checkout("alice", module, parent)
        }
        session.mapToCvs(project.get(), *roots.toTypedArray())
        refreshed(project.get())
        roots.forEach { BranchListService.getInstance(project.get()).set(it, branches, System.currentTimeMillis()) }
        return roots[0] to roots[1]
    }

    /** bob commits [file] of [root]'s module with [content] on [branch] (the trunk when null); returns his copy. */
    private fun commit(root: Path, branch: String?, file: String, content: String, copy: Path? = null): Path {
        val bob = copy ?: session.checkout("bob", module(root), session.newDirectory("${module(root)}-bob"), tag = branch)
        session.mapToCvs(project.get(), bob)
        TestData.edit(bob.resolve(file), content.toByteArray())
        session.commit(project.get(), listOf(bob.resolve(file)), "bob changes $file on ${branch ?: "the trunk"}")
        return bob
    }
}
