package by.devlab.cvs.branches

import by.devlab.cvs.CvsTestSession
import by.devlab.cvs.CvsTestSession.UpdateOptions
import by.devlab.cvs.TestData
import by.devlab.cvs.branches.BranchFixtures.refreshed
import by.devlab.cvs.branches.BranchFixtures.stillUpdating
import by.devlab.cvs.changeset.ChangesetMerger
import com.intellij.testFramework.junit5.TestApplication
import com.intellij.testFramework.junit5.fixture.projectFixture
import com.intellij.testFramework.junit5.fixture.tempPathFixture
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.RegisterExtension
import java.nio.file.Files
import java.nio.file.Path

/**
 * Capability cvs-branch-merge (design decisions 3, 4, 5, 11, 13, 14, 16): [BranchMerger] over modules checked out
 * from the throwaway server as alice; bob commits on the branches and the trunk from his own working copies.
 */
@TestApplication
class MergeBranchesTest {

    companion object {
        @JvmField
        @RegisterExtension
        val session = CvsTestSession()

        const val ONE = "one.txt"
        const val TWO = "dir/two.txt"
        const val BIN = "data.bin"
        const val NEW = "new.txt"
    }

    private val project = projectFixture(tempPathFixture(), openAfterCreation = true)
    private val prompts = TestPrompts()

    // Review focus: the merge never moves a branch or another tag; without BR_FIX_MERGED_TRUNK the merge uses one -j
    // and reports no conflict.
    @Test
    @DisplayName("Merge a branch into the trunk; First merge brings every change; Merge-point tag names")
    fun mergeABranchIntoTheTrunk() {
        val (a, b) = roots("into-trunk", listOf("BR_FIX"))
        session.tag(module(a), "RELEASE_1", "HEAD")
        val bobA = commit(a, "BR_FIX", ONE, "one\nfix\n")
        commit(a, "BR_FIX", TWO, "two\nfix\n", bobA)
        commit(b, "BR_FIX", ONE, "one\nfix\n")
        val branchNumber = session.tagOf("${module(a)}/$ONE", "BR_FIX")
        val release = session.tagOf("${module(a)}/$ONE", "RELEASE_1")

        val report = merger().merge(SwitchTarget.Branch("BR_FIX"), listOf(a, b))

        println(report?.text())
        for (root in listOf(a, b)) {
            assertEquals("one\nfix\n", text(root, ONE), "[Merge a branch into the trunk] $ONE of $root")
            assertSticky(root, "", "Merge a branch into the trunk")
        }
        assertEquals("two\nfix\n", text(a, TWO), "[First merge brings every change] $TWO of $a")
        assertEquals(listOf(module(a), module(b)), report!!.switched, "[Merge a branch into the trunk] merged roots")
        assertEquals("Merged", report.switchedLabel, "[Merge a branch into the trunk] label")
        assertTrue(report.failed.isEmpty(), "[Merge a branch into the trunk] ${report.text()}")
        assertEquals(emptyList<String>(), report.conflicts, "[First merge brings every change] conflicts")
        assertEquals(
            session.revision(bobA.resolve(ONE)), session.tagOf("${module(a)}/$ONE", "BR_FIX_MERGING_TRUNK"),
            "[Merge-point tag names] BR_FIX_MERGING_TRUNK on $ONE",
        )
        assertEquals(branchNumber, session.tagOf("${module(a)}/$ONE", "BR_FIX"), "[Merge a branch into the trunk] the branch tag must not move")
        assertEquals(release, session.tagOf("${module(a)}/$ONE", "RELEASE_1"), "[Merge a branch into the trunk] a plain tag must not move")
        assertNull(
            session.tagOf("${module(a)}/$ONE", "BR_FIX_MERGED_TRUNK"),
            "[Merge a branch into the trunk] nothing is committed, the point stays",
        )
        // Nothing reaches the trunk on the server before a commit.
        assertEquals(
            "one\n", text(session.checkout("bob", module(a), session.newDirectory("${module(a)}-check")), ONE),
            "[Merge a branch into the trunk] $ONE on the server's trunk",
        )
        // Decisions 13 and 14: the files changed with their revisions after the merge, the snapshot per file.
        val merge = checkNotNull(MergeService.getInstance(project.get()).unfinished(a)) { "[Merge a branch into the trunk] no unfinished merge recorded" }
        assertEquals("BR_FIX" to "TRUNK", merge.source to merge.target, "[Merge a branch into the trunk] recorded merge")
        assertEquals(
            mapOf(ONE to session.revision(a.resolve(ONE)), TWO to session.revision(a.resolve(TWO))), merge.files,
            "[Merge a branch into the trunk] recorded files",
        )
        assertEquals(
            mapOf(ONE to session.revision(bobA.resolve(ONE)), TWO to session.revision(bobA.resolve(TWO))), merge.snapshot,
            "[Merge a branch into the trunk] recorded snapshot",
        )
    }

    @Test
    @DisplayName("Merge the trunk into a branch; Merge-point tag names")
    fun mergeTheTrunkIntoABranch() {
        val (a, _) = roots("trunk-into", listOf("BR_FIX"))
        session.updateWith(project.get(), a, UpdateOptions(branch = "BR_FIX"))
        refreshed(project.get())
        val bob = commit(a, null, TWO, "two\ntrunk\n")

        val report = merger().merge(SwitchTarget.Trunk, listOf(a))

        println(report?.text())
        assertEquals("two\ntrunk\n", text(a, TWO), "[Merge the trunk into a branch] $TWO")
        assertSticky(a, "BR_FIX", "Merge the trunk into a branch")
        assertEquals(listOf(module(a)), report!!.switched, "[Merge the trunk into a branch] merged roots")
        assertEquals(
            session.revision(bob.resolve(TWO)), session.tagOf("${module(a)}/$TWO", "TRUNK_MERGING_BR_FIX"),
            "[Merge-point tag names] TRUNK_MERGING_BR_FIX on $TWO",
        )
        // Nothing reaches the branch on the server before a commit.
        assertEquals(
            "two\n", text(session.checkout("bob", module(a), session.newDirectory("${module(a)}-check"), tag = "BR_FIX"), TWO),
            "[Merge the trunk into a branch] $TWO on the server's branch",
        )
    }

    @Test
    @DisplayName("Merge one root")
    fun mergeOneRoot() {
        val (a, b) = roots("one", listOf("BR_FIX"))
        commit(a, "BR_FIX", ONE, "one\nfix\n")
        commit(b, "BR_FIX", ONE, "one\nfix\n")

        merger().merge(SwitchTarget.Branch("BR_FIX"), listOf(a))

        assertEquals("one\nfix\n", text(a, ONE))
        assertEquals("one\n", text(b, ONE))
        assertNull(MergeService.getInstance(project.get()).unfinished(b))
    }

    @Test
    @DisplayName("Failure in one root")
    fun failureInOneRoot() {
        val (a, b) = roots("failure", listOf("BR_FIX"))
        commit(a, "BR_FIX", ONE, "one\nfix\n")
        commit(b, "BR_FIX", ONE, "one\nfix\n")
        BranchFixtures.unreachable(a)

        val report = merger().merge(SwitchTarget.Branch("BR_FIX"), listOf(a, b))

        println(report?.text())
        assertEquals("one\nfix\n", text(b, ONE))
        assertEquals(listOf(module(b)), report!!.switched)
        assertEquals(listOf(module(a)), report.failed.map { it.first })
        assertEquals("one\n", text(a, ONE))
    }

    @Test
    @DisplayName("Root without the source is skipped")
    fun rootWithoutTheSourceIsSkipped() {
        val (a, b) = roots("lacks", emptyList())
        session.branch(module(a), "BR_FIX")
        BranchListService.getInstance(project.get()).set(a, listOf("BR_FIX"), System.currentTimeMillis())
        commit(a, "BR_FIX", ONE, "one\nfix\n")
        val before = contents(b)

        val report = merger().merge(SwitchTarget.Branch("BR_FIX"), listOf(a, b))

        println(report?.text())
        assertEquals("one\nfix\n", text(a, ONE))
        assertEquals(before, contents(b))
        assertEquals(listOf(module(a)), report!!.switched)
        assertEquals(listOf(module(b) to "lacks the branch BR_FIX"), report.skipped)
    }

    @Test
    @DisplayName("Root with an unfinished merge is skipped")
    fun rootWithAnUnfinishedMergeIsSkipped() {
        val (a, _) = roots("unfinished", listOf("BR_FIX", "BR_RELEASE"))
        commit(a, "BR_FIX", ONE, "one\nfix\n")
        commit(a, "BR_RELEASE", TWO, "two\nrelease\n")
        merger().merge(SwitchTarget.Branch("BR_FIX"), listOf(a))
        assertNotNull(MergeService.getInstance(project.get()).unfinished(a))
        val before = contents(a)

        val report = merger().merge(SwitchTarget.Branch("BR_RELEASE"), listOf(a))

        println(report?.text())
        assertEquals(before, contents(a))
        assertEquals(listOf(module(a) to "unfinished merge of BR_FIX"), report!!.skipped)
        assertNull(session.tagOf("${module(a)}/$TWO", "BR_RELEASE_MERGING_TRUNK"), "a skipped root gets no snapshot")
    }

    @Test
    @DisplayName("Root on a tag is skipped")
    fun rootOnATagIsSkipped() {
        val (a, _) = roots("on-tag", listOf("BR_FIX"))
        session.tag(module(a), "RELEASE_1", "HEAD")
        commit(a, "BR_FIX", ONE, "one\nfix\n")
        session.updateWith(project.get(), a, UpdateOptions(branch = "RELEASE_1"))
        refreshed(project.get())
        val before = contents(a)

        val report = merger().merge(SwitchTarget.Branch("BR_FIX"), listOf(a))

        println(report?.text())
        assertEquals(before, contents(a))
        assertEquals(listOf(module(a) to "not on the trunk or a branch"), report!!.skipped)
        assertTrue(report.switched.isEmpty())
    }

    @Test
    @DisplayName("Report of a merge; Merge report offers Resolve Conflicts")
    fun reportOfAMerge() {
        val (a, b) = roots("report", emptyList())
        session.branch(module(a), "BR_FIX")
        BranchListService.getInstance(project.get()).set(a, listOf("BR_FIX"), System.currentTimeMillis())
        commit(a, "BR_FIX", ONE, "one on the branch\n")
        commit(a, null, ONE, "one on the trunk\n")

        val (report, notification) = BranchFixtures.notified(project.get()) {
            merger().merge(SwitchTarget.Branch("BR_FIX"), listOf(a, b))
        }

        val text = "${notification.title}\n${notification.content}"
        println(text)
        assertEquals(listOf(module(a)), report!!.switched)
        assertEquals(listOf(module(b) to "lacks the branch BR_FIX"), report.skipped)
        assertEquals(listOf("${module(a)}/$ONE"), report.conflicts)
        assertTrue(text.contains("Merged: ${module(a)}"), text)
        assertTrue(text.contains("${module(b)}: lacks the branch BR_FIX"), text)
        assertTrue(text.contains("Conflicts: ${module(a)}/$ONE"), text)
        val conflicting = a.resolve(ONE).toAbsolutePath().normalize()
        assertEquals(listOf(conflicting), report.conflictFiles)
        assertTrue(ReportAction.ResolveConflicts(listOf(conflicting)) in report.actions, "${report.actions}")
        assertTrue("Resolve Conflicts…" in notification.actions.map { it.templateText }, "${notification.actions}")
    }

    @Test
    @DisplayName("Warning before a merge")
    fun warningBeforeAMerge() {
        val (a, b) = roots("warn", listOf("BR_FIX"))
        commit(a, "BR_FIX", ONE, "one\nfix\n")
        commit(b, "BR_FIX", ONE, "one\nfix\n")
        TestData.edit(a.resolve(TWO), "two, alice's edit\n".toByteArray())
        TestData.write(a.resolve("dir/three.txt"), "three\n".toByteArray())
        session.add(project.get(), a.resolve("dir/three.txt"))
        val stateWhenAsked = mutableListOf<Any?>()
        prompts.onAsk = {
            stateWhenAsked.addAll(listOf(a, b).map { session.tagOf("${module(it)}/$ONE", "BR_FIX_MERGING_TRUNK") })
            stateWhenAsked.addAll(listOf(a, b).map { text(it, ONE) })
        }

        merger().merge(SwitchTarget.Branch("BR_FIX"), listOf(a, b))

        println(prompts.asked)
        assertEquals(listOf("merge BR_FIX: {${module(a)}=2}"), prompts.asked)
        assertEquals(listOf(null, null, "one\n", "one\n"), stateWhenAsked, "no tag set and no file changed before the answer")
        assertEquals("one\nfix\n", text(a, ONE))
        assertEquals("one\nfix\n", text(b, ONE))
    }

    // Review focus: nothing, not even the snapshot tag, happens before the answer.
    @Test
    @DisplayName("Merge asks while the change list is still updating; Merge cancelled")
    fun mergeAsksWhileTheChangeListIsStillUpdating() {
        val (a, b) = roots("lag", listOf("BR_FIX"))
        commit(a, "BR_FIX", ONE, "one\nfix\n")
        prompts.confirmMerge = false
        var before = emptyMap<String, String>() to emptyMap<String, String>()

        val report = stillUpdating(project.get()) {
            TestData.edit(a.resolve(TWO), "two, alice's edit\n".toByteArray())
            before = contents(a) to contents(b)
            merger().merge(SwitchTarget.Branch("BR_FIX"), listOf(a, b))
        }

        println(prompts.asked)
        assertEquals(1, prompts.asked.size, "${prompts.asked}")
        assertTrue(
            prompts.asked.single().endsWith(STILL_UPDATING),
            "[Merge asks while the change list is still updating] ${prompts.asked.single()}",
        )
        assertNull(report, "[Merge cancelled] report")
        assertNull(session.tagOf("${module(a)}/$ONE", "BR_FIX_MERGING_TRUNK"), "[Merge cancelled] no snapshot tag")
        assertEquals("one\n", text(a, ONE), "[Merge cancelled] $ONE")
        assertEquals(before, contents(a) to contents(b), "[Merge cancelled] both roots unchanged")
        assertNull(MergeService.getInstance(project.get()).unfinished(a), "[Merge cancelled] unfinished merge")
    }

    @Test
    @DisplayName("Merge reloads only what the update touched")
    fun mergeReloadsOnlyWhatTheUpdateTouched() {
        val (a, _) = roots("touched", listOf("BR_FIX"))
        commit(a, "BR_FIX", ONE, "one\nfix\n")
        assertEquals("one\n", BranchFixtures.vfsText(a.resolve(ONE)))
        TestData.edit(a.resolve(TWO), "two, alice's edit\n".toByteArray())
        val behind = BranchFixtures.BehindVfs(a)
        prompts.onAsk = { behind.changeOnDisk() }

        val report = merger().merge(SwitchTarget.Branch("BR_FIX"), listOf(a))

        println(report?.text())
        assertEquals(1, prompts.asked.size, "${prompts.asked}")
        assertEquals(listOf(module(a)), report!!.switched)
        assertEquals("one\nfix\n", BranchFixtures.vfsText(a.resolve(ONE)))
        assertEquals(BranchFixtures.BehindVfs.OLD, behind.vfsTimestamp(), "the rest of the root is not reloaded")
    }

    @Test
    @DisplayName("Keyword lines do not conflict")
    fun keywordLinesDoNotConflict() {
        val (a, _) = roots("keywords", listOf("BR_FIX"), one = "\$Revision\$\nline 1\nline 2\nline 3\n")
        commit(a, "BR_FIX", ONE, "\$Revision\$\nline 1\nline 2\nline 3 on the branch\n")
        commit(a, null, ONE, "\$Revision\$\nline 1 on the trunk\nline 2\nline 3\n")

        val report = merger().merge(SwitchTarget.Branch("BR_FIX"), listOf(a))

        println(report?.text())
        val lines = text(a, ONE).lines()
        println(lines)
        assertEquals(emptyList<String>(), report!!.conflicts)
        assertTrue("line 1 on the trunk" in lines && "line 3 on the branch" in lines, "$lines")
        assertFalse(lines.any { it.startsWith("<<<<<<<") }, "$lines")
    }

    // Review focus: only merged files keep -kk (owner decision 29); a binary file stays -kb, a local edit stays.
    @Test
    @DisplayName("Untouched files keep their keyword options")
    fun untouchedFilesKeepTheirKeywordOptions() {
        val (a, b) = roots("kk-scope", listOf("BR_FIX"), one = "\$Revision\$\none\n", binary = true, two = "\$Revision\$\ntwo\n")
        commit(a, "BR_FIX", ONE, "\$Revision\$\none\nfix\n")
        commit(b, "BR_FIX", ONE, "\$Revision\$\none\nfix\n")
        TestData.edit(b.resolve(TWO), "\$Revision: 1.1.1.1 \$\ntwo\nalice's edit\n".toByteArray())
        refreshed(project.get())

        val report = merger().merge(SwitchTarget.Branch("BR_FIX"), listOf(a, b))

        println(report?.text())
        assertEquals(listOf(module(a), module(b)), report!!.switched)
        assertTrue(report.failed.isEmpty() && report.conflicts.isEmpty(), report.text())
        for (root in listOf(a, b)) {
            assertEquals("-kk", session.keywordSubstitution(root.resolve(ONE)), "merged $ONE of $root")
            assertEquals("", session.keywordSubstitution(root.resolve(TWO)), "untouched $TWO of $root")
            assertEquals("-kb", session.keywordSubstitution(root.resolve(BIN)), "untouched $BIN of $root")
            assertArrayEquals(byteArrayOf(0, 1, 2, 3, 4), Files.readAllBytes(root.resolve(BIN)))
        }
        assertEquals("\$Revision: 1.1.1.1 \$\ntwo\n", text(a, TWO), "keywords expand again in the untouched file")
        assertEquals("\$Revision: 1.1.1.1 \$\ntwo\nalice's edit\n", text(b, TWO), "the local edit stays")
        assertEquals(mapOf(ONE to session.revision(a.resolve(ONE))), MergeService.getInstance(project.get()).unfinished(a)?.files)
    }

    // Review focus: a cancel before the first root moves no snapshot tag and records no merge.
    @Test
    @DisplayName("Merge cancelled before any root")
    fun mergeCancelledBeforeAnyRoot() {
        val (a, b) = roots("cancel-before", listOf("BR_FIX"))
        commit(a, "BR_FIX", ONE, "one\nfix\n")
        commit(b, "BR_FIX", ONE, "one\nfix\n")
        TestData.edit(a.resolve(TWO), "two, alice's edit\n".toByteArray())
        val before = contents(a) to contents(b)

        val (report, _) = BranchFixtures.notified(project.get()) {
            runCancellable(CancellingIndicator.atOnce()) { merger().merge(SwitchTarget.Branch("BR_FIX"), listOf(a, b)) }
        }

        println(report?.text())
        // Cancelled during the preparation: the question about the edit is not asked.
        assertEquals(emptyList<String>(), prompts.asked)
        assertEquals(before, contents(a) to contents(b))
        for (root in listOf(a, b)) {
            assertNull(MergeService.getInstance(project.get()).unfinished(root), "unfinished merge of $root")
            assertNull(session.tagOf("${module(root)}/$ONE", "BR_FIX_MERGING_TRUNK"), "snapshot tag of $root")
            assertNull(session.tagOf("${module(root)}/$ONE", "BR_FIX_MERGED_TRUNK"), "merge point of $root")
        }
        assertEquals(listOf(module(a) to "cancelled", module(b) to "cancelled"), report!!.skipped)
        assertEquals(emptyList<String>(), report.switched)
    }

    // Review focus: the changed files are recorded under the cancelled indicator.
    @Test
    @DisplayName("Merge cancelled during a root; Cancelled merge root is not merged again")
    fun mergeCancelledDuringARoot() {
        val (a, b) = roots("cancel-during", listOf("BR_FIX"))
        commit(a, "BR_FIX", ONE, "one\nfix\n")
        commit(b, "BR_FIX", ONE, "one\nfix\n")
        val bBefore = contents(b)
        val (cancelled, _) = BranchFixtures.notified(project.get()) {
            runCancellable(CancellingIndicator.onFileOf(a)) { merger().merge(SwitchTarget.Branch("BR_FIX"), listOf(a, b)) }
        }

        checkNotNull(cancelled) { "[Merge cancelled during a root] no report" }
        println(cancelled.text())
        val merge = checkNotNull(MergeService.getInstance(project.get()).unfinished(a)) {
            "[Merge cancelled during a root] no unfinished merge recorded"
        }
        assertEquals("BR_FIX", merge.source, "[Merge cancelled during a root] recorded source")
        assertTrue(merge.files.isNotEmpty(), "[Merge cancelled during a root] recorded files ${merge.files}")
        assertEquals(bBefore, contents(b), "[Merge cancelled during a root] ${module(b)} unchanged")
        assertNull(MergeService.getInstance(project.get()).unfinished(b), "[Merge cancelled during a root] unfinished merge of ${module(b)}")
        assertNull(
            session.tagOf("${module(b)}/$ONE", "BR_FIX_MERGING_TRUNK"),
            "[Merge cancelled during a root] no snapshot tag in the root not reached",
        )
        assertNull(session.tagOf("${module(a)}/$ONE", "BR_FIX_MERGED_TRUNK"), "[Merge cancelled during a root] the merge point stays")
        assertEquals(
            listOf(module(a) to BranchMerger.PARTLY_MERGED), cancelled.cancelled,
            "[Merge cancelled during a root] cancelled roots",
        )
        assertEquals(listOf(module(b) to "cancelled"), cancelled.skipped, "[Merge cancelled during a root] skipped roots")
        assertEquals(emptyList<String>(), cancelled.switched, "[Merge cancelled during a root] merged roots")
        assertTrue(cancelled.failed.isEmpty(), "[Merge cancelled during a root] failed roots: ${cancelled.failed}")

        val report = merger().merge(SwitchTarget.Branch("BR_FIX"), listOf(a, b))

        println(report?.text())
        assertEquals(
            listOf(module(a) to "$UNFINISHED_MERGE BR_FIX"), report!!.skipped,
            "[Cancelled merge root is not merged again] skipped roots",
        )
        assertEquals(listOf(module(b)), report.switched, "[Cancelled merge root is not merged again] merged roots")
    }

    @Test
    @DisplayName("Binary file in a branch merge")
    fun binaryFileInABranchMerge() {
        val (a, _) = roots("binary", listOf("BR_FIX"), binary = true)
        val bob = session.checkout("bob", module(a), session.newDirectory("${module(a)}-bob"), tag = "BR_FIX")
        session.mapToCvs(project.get(), bob)
        TestData.edit(bob.resolve(BIN), byteArrayOf(0, 1, 9, 3, 4))
        session.commit(project.get(), listOf(bob.resolve(BIN)), "bob changes $BIN on BR_FIX")

        val report = merger().merge(SwitchTarget.Branch("BR_FIX"), listOf(a))

        println(report?.text())
        assertArrayEquals(byteArrayOf(0, 1, 9, 3, 4), Files.readAllBytes(a.resolve(BIN)))
        assertEquals("-kb", session.keywordSubstitution(a.resolve(BIN)))
        assertEquals(listOf(module(a)), report!!.switched)
        assertTrue(report.failed.isEmpty(), report.text())
        // cvs 1.11 replaces a binary file and keeps the old one as .#<file>.<rev> whether or not both sides changed it.
        val backup = ".#$BIN.${session.revision(a.resolve(BIN))}"
        assertArrayEquals(byteArrayOf(0, 1, 2, 3, 4), Files.readAllBytes(a.resolve(backup)))
        assertEquals(emptyList<String>(), report.conflicts, report.text())
        assertEquals(listOf("${module(a)}/$BIN (yours: $backup)"), report.replaced)
        assertTrue(report.text().contains("${BranchReport.REPLACED}: ${module(a)}/$BIN (yours: $backup)"), report.text())
        val binaryPath = a.resolve(BIN).toAbsolutePath().normalize()
        assertEquals(listOf(ReportAction.ResolveConflicts(listOf(binaryPath), listOf(binaryPath))), report.actions)
    }

    // Review focus: javacvs would overwrite the local file; cvs 1.11 refuses ("move away new.txt; it is in the way").
    @Test
    @DisplayName("Local file in the way of an added file")
    fun localFileInTheWayOfAnAddedFile() {
        val (a, _) = roots("in-the-way", listOf("BR_FIX"))
        val bob = session.checkout("bob", module(a), session.newDirectory("${module(a)}-bob"), tag = "BR_FIX")
        session.mapToCvs(project.get(), bob)
        TestData.write(bob.resolve(NEW), "new on the branch\n".toByteArray())
        BranchFixtures.virtualFile(bob).refresh(false, true)
        session.add(project.get(), bob.resolve(NEW))
        TestData.edit(bob.resolve(ONE), "one\nfix\n".toByteArray())
        session.commit(project.get(), listOf(bob.resolve(NEW), bob.resolve(ONE)), "bob adds $NEW on BR_FIX")
        TestData.write(a.resolve(NEW), "local new\n".toByteArray())
        refreshed(project.get())

        val report = merger().merge(SwitchTarget.Branch("BR_FIX"), listOf(a))

        println(report?.text())
        assertEquals("local new\n", text(a, NEW))
        assertFalse(Files.readString(a.resolve("CVS/Entries")).contains("/$NEW/"), "the local file is not scheduled")
        assertEquals("one\nfix\n", text(a, ONE))
        assertEquals(listOf("${module(a)}/$NEW" to ChangesetMerger.inTheWay(NEW)), report!!.failed)
    }

    private fun merger() = BranchMerger(project.get(), prompts)

    private fun module(root: Path): String = root.fileName.toString()

    private fun text(root: Path, file: String): String = TestData.text(root.resolve(file), Charsets.UTF_8)

    /** Every working file of [root] with its content, below the root. */
    private fun contents(root: Path): Map<String, String> =
        session.workingFiles(root).associate { root.relativize(it).toString().replace('\\', '/') to TestData.text(it, Charsets.UTF_8) }

    /**
     * Two modules `<prefix>-a` and `<prefix>-b` with [ONE] (holding [one]) and [TWO], [branches] made on both, checked
     * out side by side as alice, mapped to CVS, with both lists remembered as [branches].
     */
    private fun roots(
        prefix: String,
        branches: List<String>,
        one: String = "one\n",
        binary: Boolean = false,
        two: String = "two\n",
    ): Pair<Path, Path> {
        session.useEncoding(Charsets.UTF_8)
        val parent = session.newDirectory("$prefix-wc")
        val roots = listOf("$prefix-a", "$prefix-b").map { module ->
            val seed = session.newDirectory("$module-seed")
            TestData.write(seed.resolve(ONE), one.toByteArray())
            TestData.write(seed.resolve(TWO), two.toByteArray())
            if (binary) TestData.write(seed.resolve(BIN), byteArrayOf(0, 1, 2, 3, 4))
            session.importModule("alice", seed, module, binaryExtensions = if (binary) listOf("bin") else emptyList())
            branches.forEach { session.branch(module, it) }
            session.checkout("alice", module, parent)
        }
        session.mapToCvs(project.get(), *roots.toTypedArray())
        refreshed(project.get())
        roots.forEach { BranchListService.getInstance(project.get()).set(it, branches, System.currentTimeMillis()) }
        return roots[0] to roots[1]
    }

    /**
     * bob commits [file] of [root]'s module with [content] on [branch] (the trunk when null), from [copy] or a new
     * working copy of his; returns the working copy.
     */
    private fun commit(root: Path, branch: String?, file: String, content: String, copy: Path? = null): Path {
        val bob = copy ?: session.checkout("bob", module(root), session.newDirectory("${module(root)}-bob"), tag = branch)
        session.mapToCvs(project.get(), bob)
        TestData.edit(bob.resolve(file), content.toByteArray())
        session.commit(project.get(), listOf(bob.resolve(file)), "bob changes $file on ${branch ?: "the trunk"}")
        return bob
    }

    /** Asserts that every working file of [root] carries [tag]; a failure names [scenario] when given. */
    private fun assertSticky(root: Path, tag: String, scenario: String? = null) {
        val prefix = scenario?.let { "[$it] " } ?: ""
        val files = session.workingFiles(root)
        assertFalse(files.isEmpty(), "${prefix}files of $root")
        for (file in files) assertEquals(tag, session.stickyTag(file), "${prefix}sticky tag of $file")
    }
}
