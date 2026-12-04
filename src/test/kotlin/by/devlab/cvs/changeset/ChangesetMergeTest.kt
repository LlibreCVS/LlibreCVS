package by.devlab.cvs.changeset

import by.devlab.cvs.CvsTestSession
import by.devlab.cvs.CvsTestSession.UpdateOptions
import by.devlab.cvs.TestData
import by.devlab.cvs.branches.BranchFixtures
import by.devlab.cvs.branches.BranchFixtures.refreshed
import by.devlab.cvs.branches.BranchKind
import by.devlab.cvs.branches.BranchReport
import by.devlab.cvs.branches.CancellingIndicator
import by.devlab.cvs.branches.BranchState
import by.devlab.cvs.branches.LocalChanges
import by.devlab.cvs.branches.ReportAction
import by.devlab.cvs.branches.STILL_UPDATING
import by.devlab.cvs.branches.TestPrompts
import by.devlab.cvs.branches.runCancellable
import by.devlab.cvs.changeset.ChangesetJoins.Direction
import com.intellij.cvsSupport2.changeBrowser.CvsChangeList
import com.intellij.cvsSupport2.config.CvsConfiguration
import com.intellij.cvsSupport2.connections.CvsRootParser
import com.intellij.testFramework.junit5.TestApplication
import com.intellij.testFramework.junit5.fixture.projectFixture
import com.intellij.testFramework.junit5.fixture.tempPathFixture
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.RegisterExtension
import java.nio.file.Files
import java.nio.file.Path

/**
 * Capability changeset-merge (single-changeset-merge design decisions 5-18): [ChangesetMerger] over modules checked
 * out from the throwaway server as alice; changesets are read from the server's log as the Repository view reads them.
 */
@TestApplication
class ChangesetMergeTest {

    companion object {
        @JvmField
        @RegisterExtension
        val session = CvsTestSession()

        const val ONE = "one.txt"
        const val TWO = "dir/two.txt"
        const val BIN = "data.bin"
        const val NEW = "new.txt"

        /** Longer than a CVS date's resolution (one second), so that commits fall in different seconds. */
        const val PAUSE = 1_100L
    }

    private val project = projectFixture(tempPathFixture(), openAfterCreation = true)
    private val prompts = TestPrompts()

    // --- Roots and files that cannot take the changeset are skipped ---

    @Test
    @DisplayName("Root on a tag is skipped by a changeset merge")
    fun rootOnATagIsSkippedByAChangesetMerge() {
        val module = module("tagroot")
        val a = copy(module, "module-a")
        val b = copy(module, "module-b")
        val trunk = copy(module, "tagroot-trunk")
        edit(trunk, ONE, "one, changeset\n", "the changeset")
        session.tag(module, "RELEASE_1", "1.1.1.1")
        session.updateWith(project.get(), a, UpdateOptions(branch = "RELEASE_1"))
        refreshed(project.get())

        val report = merger().run(changeset(trunk, "the changeset"), Direction.MERGE, listOf(a, b))!!

        println(report.text())
        assertEquals("one\n", text(a, ONE))
        assertEquals(listOf("module-a" to ChangesetMerger.NOT_ON_TRUNK_OR_BRANCH), report.skipped)
        assertEquals("one, changeset\n", text(b, ONE))
        assertEquals(listOf("module-b"), report.switched)
    }

    @Test
    @DisplayName("Root without the changeset's files is skipped")
    fun rootWithoutTheChangesetsFilesIsSkipped() {
        val a = root("nofiles-a")
        val b = root("nofiles-b")
        edit(a, ONE, "one, changeset\n", "the changeset")
        val before = contents(b)

        val report = merger().run(changeset(a, "the changeset"), Direction.MERGE, listOf(a, b))!!

        println(report.text())
        assertEquals(before, contents(b))
        assertEquals(listOf(name(b) to ChangesetMerger.NO_FILES), report.skipped)
    }

    @Test
    @DisplayName("File whose folder is missing is skipped")
    fun fileWhoseFolderIsMissingIsSkipped() {
        val module = module("nofolder")
        val target = copy(module, "nofolder-target")
        val source = copy(module, "nofolder-source")
        Files.createDirectories(source.resolve("newdir"))
        BranchFixtures.virtualFile(source).refresh(false, true)
        session.add(project.get(), source.resolve("newdir"))
        TestData.write(source.resolve("newdir/new.txt"), "new\n".toByteArray())
        TestData.edit(source.resolve(ONE), "one, changeset\n".toByteArray())
        session.add(project.get(), source.resolve("newdir/new.txt"))
        session.commit(project.get(), listOf(source.resolve("newdir/new.txt"), source.resolve(ONE)), "the changeset")

        val report = merger().run(changeset(source, "the changeset"), Direction.MERGE, listOf(target))!!

        println(report.text())
        assertEquals(listOf("nofolder-target/newdir/new.txt" to ChangesetMerger.NO_FOLDER), report.skipped)
        assertFalse(Files.exists(target.resolve("newdir")))
        assertEquals("one, changeset\n", text(target, ONE))
        assertEquals(listOf("nofolder-target"), report.switched)
    }

    // Review focus 1 and 2: each file goes to the root of its module, also when CVS/Repository is absolute.
    @Test
    @DisplayName("Changeset files found in each root")
    fun changesetFilesFoundInEachRoot() {
        val a = root("map-a")
        val b = root("map-b")
        val repository = CvsRootParser.valueOf(Files.readString(b.resolve("CVS/Root")).trim(), false).REPOSITORY.trimEnd('/')
        Files.writeString(b.resolve("CVS/Repository"), "$repository/${module(b)}\n")
        val revisions = listOf(
            CvsChangeList.FileRevision("${module(a)}/$ONE", "1.2", false, 0),
            CvsChangeList.FileRevision("${module(a)}/$TWO", "1.2", false, 0),
            CvsChangeList.FileRevision("${module(b)}/x.txt", "1.2", false, 0),
            CvsChangeList.FileRevision("${module(b)}/$TWO", "1.2", false, 0),
        )

        val plan = merger().plan(revisions, Direction.MERGE, listOf(a, b))

        scenario("Changeset files found in each root") {
            assertEquals(listOf(a.resolve(ONE), a.resolve(TWO)), plan[0].files.map { it.file })
            assertEquals(listOf(b.resolve("x.txt"), b.resolve(TWO)), plan[1].files.map { it.file })
        }
    }

    // --- Merge brings exactly the changeset's changes; No sticky keyword option remains ---

    @Test
    @DisplayName("Changeset merged into a branch root; Merge with expanded keywords does not conflict; Keyword option restored after a merge; Nothing is committed and no tag is moved; Keywords expand after the commit")
    fun changesetMergedIntoABranchRoot() {
        val module = module("branchroot", one = lines())
        session.branch(module, "BR_FIX")
        val a = copy(module, "branch-a")
        session.updateWith(project.get(), a, UpdateOptions(branch = "BR_FIX"))
        edit(a, ONE, lines(5 to "L5 branch"), "a branch edit")
        val headerBefore = text(a, ONE).lines().first()
        val trunk = copy(module, "branch-trunk")
        edit(trunk, ONE, lines(2 to "L2 changeset"), "the changeset")
        Thread.sleep(PAUSE)
        edit(trunk, ONE, lines(2 to "L2 changeset", 4 to "L4 later"), "a later edit")
        refreshed(project.get())
        val branchRevision = session.revision(a.resolve(ONE))
        val repositoryBefore = session.server.cvs("rlog", module)

        val report = merger().run(changeset(trunk, "the changeset"), Direction.MERGE, listOf(a))!!

        println(report.text())
        assertTrue(headerBefore.startsWith("\$Header: ") && headerBefore.contains(branchRevision), headerBefore)
        assertEquals(lines(2 to "L2 changeset", 5 to "L5 branch").lines().drop(1), text(a, ONE).lines().drop(1))
        assertEquals(listOf("branch-a"), report.switched)
        assertTrue(report.conflicts.isEmpty() && report.failed.isEmpty(), report.text())
        assertEquals(BranchState(BranchKind.BRANCH, "BR_FIX"), BranchState.read(a))
        assertEquals("BR_FIX", session.stickyTag(a.resolve(ONE)))
        assertEquals("", session.keywordSubstitution(a.resolve(ONE)), "no sticky keyword option is left")
        assertEquals(branchRevision, session.revision(a.resolve(ONE)), "nothing is committed")
        assertEquals(repositoryBefore, session.server.cvs("rlog", module), "the same revisions and tags")
        assertEquals(listOf(a.resolve(ONE)), changed(a), "the merged file is shown as modified")

        session.commit(project.get(), listOf(a.resolve(ONE)), "the merge")

        val header = text(a, ONE).lines().first()
        assertTrue(header.startsWith("\$Header: ") && header.contains(session.revision(a.resolve(ONE))), header)
    }

    @Test
    @DisplayName("Added file merged; Removed file merged")
    fun addedFileMergedRemovedFileMerged() {
        val module = module("addremove")
        session.branch(module, "BR_FIX")
        val a = copy(module, "addremove-a")
        session.updateWith(project.get(), a, UpdateOptions(branch = "BR_FIX"))
        val trunk = copy(module, "addremove-trunk")
        addAndRemove(trunk, "the changeset")
        refreshed(project.get())

        val report = merger().run(changeset(trunk, "the changeset"), Direction.MERGE, listOf(a))!!

        println(report.text())
        assertTrue(report.conflicts.isEmpty() && report.failed.isEmpty(), report.text())
        assertEquals("new\n", text(a, NEW))
        assertEquals("0", session.revision(a.resolve(NEW)), "scheduled for addition")
        assertFalse(Files.exists(a.resolve(ONE)))
        assertTrue(session.revision(a.resolve(ONE)).startsWith("-"), "scheduled for removal")
    }

    // --- Undo reverses exactly the changeset's changes ---

    // Review focus 5: the removed file had no entry before its undo, so it gets no keyword option.
    @Test
    @DisplayName("Added file undone; Removed file undone")
    fun addedFileUndoneRemovedFileUndone() {
        val root = root("undoadd")
        addAndRemove(root, "the changeset")

        val report = merger().run(changeset(root, "the changeset"), Direction.UNDO, listOf(root))!!

        println(report.text())
        assertTrue(report.conflicts.isEmpty() && report.failed.isEmpty(), report.text())
        assertFalse(Files.exists(root.resolve(NEW)))
        assertTrue(session.revision(root.resolve(NEW)).startsWith("-"), "scheduled for removal")
        assertEquals("one\n", text(root, ONE))
        assertEquals("0", session.revision(root.resolve(ONE)), "scheduled for addition")
        assertEquals("", session.keywordSubstitution(root.resolve(ONE)), "no keyword option")
    }

    @Test
    @DisplayName("Changed file undone with a later edit kept")
    fun changedFileUndoneWithALaterEditKept() {
        val root = root("undo", one = lines())
        edit(root, ONE, lines(2 to "L2 changeset"), "the changeset")
        Thread.sleep(PAUSE)
        edit(root, ONE, lines(2 to "L2 changeset", 4 to "L4 later"), "a later edit")
        assertTrue(text(root, ONE).startsWith("\$Header: "), "the header is expanded")

        val report = merger().run(changeset(root, "the changeset"), Direction.UNDO, listOf(root))!!

        println(report.text())
        assertEquals(lines(4 to "L4 later").lines().drop(1), text(root, ONE).lines().drop(1))
        assertTrue(report.conflicts.isEmpty() && report.failed.isEmpty(), report.text())
        assertEquals("", session.keywordSubstitution(root.resolve(ONE)))
    }

    @Test
    @DisplayName("Keyword option restored after a conflict; Conflict offers Resolve Conflicts")
    fun keywordOptionRestoredAfterAConflict() {
        val module = module("conflict", one = lines())
        session.branch(module, "BR_FIX")
        val a = copy(module, "conflict-a")
        session.updateWith(project.get(), a, UpdateOptions(branch = "BR_FIX"))
        edit(a, ONE, lines(2 to "L2 branch"), "a branch edit")
        val trunk = copy(module, "conflict-trunk")
        edit(trunk, ONE, lines(2 to "L2 changeset"), "the changeset")
        refreshed(project.get())

        val (report, notification) = BranchFixtures.notified(project.get()) {
            merger().run(changeset(trunk, "the changeset"), Direction.MERGE, listOf(a))!!
        }

        println(report.text())
        assertEquals(listOf("conflict-a/$ONE"), report.conflicts)
        assertEquals(listOf("Resolve Conflicts…"), notification.actions.map { it.templateText })
        assertEquals("", session.keywordSubstitution(a.resolve(ONE)), "the option from before the merge")
    }

    // Review focus 3: CVS answers "already contains the differences"; not a failure, not a conflict.
    @Test
    @DisplayName("Unchanged file keeps expanded keywords")
    fun unchangedFileKeepsExpandedKeywords() {
        val root = root("present", one = lines())
        edit(root, ONE, lines(2 to "L2 changeset"), "the changeset")
        assertEquals(emptyList<Path>(), changed(root))

        val report = merger().run(changeset(root, "the changeset"), Direction.MERGE, listOf(root))!!

        println(report.text())
        scenario("Unchanged file keeps expanded keywords") {
            assertEquals(lines(2 to "L2 changeset").lines().drop(1), text(root, ONE).lines().drop(1))
            assertTrue(text(root, ONE).startsWith("\$Header: "), "the header is expanded")
            assertEquals("", session.keywordSubstitution(root.resolve(ONE)))
            assertEquals(emptyList<Path>(), changed(root), "the file is not modified")
            assertTrue(report.conflicts.isEmpty() && report.failed.isEmpty(), report.text())
        }

        val configuration = CvsConfiguration.getInstance(project.get())
        configuration.MAKE_NEW_FILES_READONLY = true
        try {
            val readonly = root("readonly", one = lines())
            edit(readonly, ONE, lines(2 to "L2 changeset"), "the changeset")

            val readonlyReport = merger().run(changeset(readonly, "the changeset"), Direction.MERGE, listOf(readonly))!!

            println(readonlyReport.text())
            scenario("Unchanged file keeps expanded keywords (read-only files)") {
                assertTrue(text(readonly, ONE).startsWith("\$Header: "), "the header is expanded")
                assertEquals(lines(2 to "L2 changeset").lines().drop(1), text(readonly, ONE).lines().drop(1))
                assertTrue(
                    readonlyReport.failed.isEmpty() && readonlyReport.notes.none { it.contains(ChangesetMerger.KEYWORDS_COMPRESSED) },
                    readonlyReport.text(),
                )
                assertEquals(emptyList<Path>(), Files.list(readonly).use { files -> files.filter { it.fileName.toString().contains("librecvs") }.toList() })
            }
        } finally {
            configuration.MAKE_NEW_FILES_READONLY = false
        }
    }

    @Test
    @DisplayName("Binary file stays binary")
    fun binaryFileStaysBinary() {
        val root = root("binary", binary = true)
        val before = byteArrayOf(0, 1, 2, 3, 4)
        TestData.edit(root.resolve(BIN), byteArrayOf(0, 1, 9, 3, 4))
        session.commit(project.get(), listOf(root.resolve(BIN)), "the changeset")

        val report = merger().run(changeset(root, "the changeset"), Direction.UNDO, listOf(root))!!

        println(report.text())
        assertArrayEquals(before, Files.readAllBytes(root.resolve(BIN)))
        assertEquals("-kb", session.keywordSubstitution(root.resolve(BIN)))
        assertTrue(report.failed.isEmpty(), report.text())
        replacedBinaryFileInAChangesetUndo(root, report)
    }

    /** Scenario "Replaced binary file in a changeset undo": the binary file is replaced, not a conflict. */
    private fun replacedBinaryFileInAChangesetUndo(root: Path, report: BranchReport) {
        val backup = ".#$BIN.${session.revision(root.resolve(BIN))}"
        assertArrayEquals(byteArrayOf(0, 1, 9, 3, 4), Files.readAllBytes(root.resolve(backup)))
        assertEquals(emptyList<String>(), report.conflicts, report.text())
        assertEquals(listOf("${root.fileName}/$BIN (yours: $backup)"), report.replaced)
        assertTrue(report.text().contains("${BranchReport.REPLACED}: ${root.fileName}/$BIN (yours: $backup)"), report.text())
        val binaryPath = root.resolve(BIN).toAbsolutePath().normalize()
        assertEquals(listOf(ReportAction.ResolveConflicts(listOf(binaryPath), listOf(binaryPath))), report.actions)
    }

    @Test
    @DisplayName("Failure in one root does not stop the changeset merge")
    fun failureInOneRootDoesNotStopTheChangesetMerge() {
        val module = module("failure", one = lines())
        val a = copy(module, "failure-a")
        val b = copy(module, "failure-b")
        val trunk = copy(module, "failure-trunk")
        edit(trunk, ONE, lines(2 to "L2 changeset"), "the changeset")
        BranchFixtures.unreachable(a)

        val report = merger().run(changeset(trunk, "the changeset"), Direction.MERGE, listOf(a, b))!!

        println(report.text())
        assertEquals(listOf("failure-b"), report.switched)
        assertEquals(listOf("failure-a"), report.failed.map { it.first })
        assertEquals(lines(2 to "L2 changeset").lines().drop(1), text(b, ONE).lines().drop(1))
        assertEquals(lines().lines().drop(1), text(a, ONE).lines().drop(1))
    }

    // --- Uncommitted changes in the changeset's files are confirmed ---

    @Test
    @DisplayName("Declined confirmation changes nothing; Changes in other files are not asked about; Confirmed merge keeps the local edit")
    fun confirmationOfUncommittedChanges() {
        val module = module("confirm", one = lines())
        val root = copy(module, "confirm-m")
        val other = copy(module, "confirm-other")
        val trunk = copy(module, "confirm-trunk")
        edit(trunk, ONE, lines(2 to "L2 changeset"), "the changeset")
        refreshed(project.get())
        val changeset = changeset(trunk, "the changeset")
        prompts.confirmMerge = false

        TestData.edit(other.resolve(TWO), "two, local\n".toByteArray())
        val onlyOther = merger().run(changeset, Direction.MERGE, listOf(other))!!

        println(onlyOther.text())
        scenario("Changes in other files are not asked about") {
            assertEquals(emptyList<String>(), prompts.asked)
            assertEquals(lines(2 to "L2 changeset").lines().drop(1), text(other, ONE).lines().drop(1))
            assertEquals("two, local\n", text(other, TWO))
        }

        TestData.edit(root.resolve(ONE), lines(4 to "L4 local").toByteArray())
        TestData.edit(root.resolve(TWO), "two, local\n".toByteArray())
        val before = contents(root)
        prompts.confirmMerge = false

        val declined = merger().run(changeset, Direction.MERGE, listOf(root))

        scenario("Declined confirmation changes nothing") {
            assertEquals(null, declined)
            assertEquals(before, contents(root))
        }
        scenario("Changes in other files are not asked about") {
            assertEquals(listOf("merge changeset ${changeset.number}: {confirm-m=1}"), prompts.asked, "only $ONE is counted")
        }

        prompts.confirmMerge = true
        val report = merger().run(changeset, Direction.MERGE, listOf(root))!!

        println(report.text())
        scenario("Confirmed merge keeps the local edit") {
            assertEquals(2, prompts.asked.size, prompts.asked.toString())
            assertEquals(lines(2 to "L2 changeset", 4 to "L4 local").lines().drop(1), text(root, ONE).lines().drop(1))
            assertTrue(report.conflicts.isEmpty() && report.failed.isEmpty(), report.text())
        }
        scenario("Changes in other files are not asked about") {
            assertEquals("two, local\n", text(root, TWO))
        }
    }

    // --- A changeset merge asks while the change list is still updating ---

    @Test
    @DisplayName("Changeset merge asks while the change list is still updating; Changeset undo reports that the change list was still updating")
    fun changesetMergeAsksWhileTheChangeListIsStillUpdating() {
        val (root, changeset) = trunkWithChangeset("lag")
        val before = contents(root)
        prompts.confirmMerge = false

        val declined = BranchFixtures.stillUpdating(project.get()) { merger().run(changeset, Direction.MERGE, listOf(root)) }

        println(prompts.asked)
        scenario("Changeset merge asks while the change list is still updating") {
            assertEquals(1, prompts.asked.size, "${prompts.asked}")
            assertTrue(prompts.asked.single().endsWith(STILL_UPDATING), prompts.asked.single())
            assertEquals(null, declined)
            assertEquals(before, contents(root))
        }

        session.update(project.get(), root)
        refreshed(project.get())
        check(text(root, ONE).lines().drop(1) == lines(2 to "L2 changeset").lines().drop(1)) { "the root has the changeset" }
        prompts.confirmMerge = true

        val report = BranchFixtures.stillUpdating(project.get()) { merger().run(changeset, Direction.UNDO, listOf(root)) }!!

        println(report.text())
        scenario("Changeset undo reports that the change list was still updating") {
            assertEquals(2, prompts.asked.size, "${prompts.asked}")
            assertTrue(prompts.asked.last().endsWith(STILL_UPDATING), prompts.asked.last())
            assertEquals(lines().lines().drop(1), text(root, ONE).lines().drop(1))
            assertTrue(report.notes.any { it.startsWith("The change list was still updating") }, report.text())
        }
    }

    // --- One report per changeset merge or undo ---

    @Test
    @DisplayName("Change that CVS does not apply is reported")
    fun changeThatCvsDoesNotApplyIsReported() {
        val module = module("notapplied")
        session.branch(module, "BR_FIX")
        val a = copy(module, "notapplied-a")
        session.updateWith(project.get(), a, UpdateOptions(branch = "BR_FIX"))
        edit(a, ONE, "one on the branch\n", "a branch edit")
        val trunk = copy(module, "notapplied-trunk")
        session.removeAndCommit(project.get(), trunk.resolve(ONE), "the changeset")
        refreshed(project.get())

        val report = merger().run(changeset(trunk, "the changeset"), Direction.MERGE, listOf(a))!!

        println(report.text())
        assertEquals("one on the branch\n", text(a, ONE))
        val note = report.notes.single { it.startsWith("Not changed: notapplied-a/$ONE: ") }
        assertTrue(note.length > "Not changed: notapplied-a/$ONE: ".length, note)
        assertTrue(report.conflicts.isEmpty() && report.failed.isEmpty(), report.text())
    }

    @Test
    @DisplayName("Failed file does not stop its root")
    fun failedFileDoesNotStopItsRoot() {
        val module = module("failedfile", one = lines())
        session.branch(module, "BR_FIX")
        val a = copy(module, "failedfile-a")
        session.updateWith(project.get(), a, UpdateOptions(branch = "BR_FIX"))
        val trunk = copy(module, "failedfile-trunk")
        TestData.write(trunk.resolve(NEW), "new\n".toByteArray())
        BranchFixtures.virtualFile(trunk).refresh(false, true)
        session.add(project.get(), trunk.resolve(NEW))
        TestData.edit(trunk.resolve(ONE), lines(2 to "L2 changeset").toByteArray())
        session.commit(project.get(), listOf(trunk.resolve(NEW), trunk.resolve(ONE)), "the changeset")
        TestData.write(a.resolve(NEW), "local new\n".toByteArray())
        refreshed(project.get())

        val report = merger().run(changeset(trunk, "the changeset"), Direction.MERGE, listOf(a))!!

        println(report.text())
        assertEquals(listOf("failedfile-a/$NEW" to ChangesetMerger.inTheWay(NEW)), report.failed)
        assertEquals("local new\n", text(a, NEW))
        assertFalse(Files.readString(a.resolve("CVS/Entries")).contains("/$NEW/"), "the local file is not scheduled")
        assertEquals(lines(2 to "L2 changeset").lines().drop(1), text(a, ONE).lines().drop(1))
        assertEquals(listOf("failedfile-a"), report.switched)
    }

    @Test
    @DisplayName("Files brought to their branch head are named")
    fun filesBroughtToTheirBranchHeadAreNamed() {
        val module = module("head", one = lines())
        val root = copy(module, "head-r")
        edit(root, ONE, lines(2 to "L2 changeset"), "the changeset")
        Thread.sleep(PAUSE)
        val other = copy(module, "head-other")
        edit(other, ONE, lines(2 to "L2 changeset", 4 to "L4 later"), "a later edit")
        refreshed(project.get())

        val report = merger().run(changeset(root, "the changeset"), Direction.UNDO, listOf(root))!!

        println(report.text())
        assertEquals(listOf("${ChangesetMerger.ALSO_UPDATED} head-r/$ONE"), report.notes)
        assertEquals(lines(4 to "L4 later").lines().drop(1), text(root, ONE).lines().drop(1))
    }

    // Review focus 4: the cancel during a file of the first root leaves no sticky -kk.
    @Test
    @DisplayName("Cancelled changeset merge is reported; Keyword option restored after a cancel")
    fun cancelledChangesetMergeIsReported() {
        val module = module("cancel", one = lines())
        val a = copy(module, "cancel-a")
        val b = copy(module, "cancel-b")
        val trunk = copy(module, "cancel-trunk")
        edit(trunk, ONE, lines(2 to "L2 changeset"), "the changeset")
        val changeset = changeset(trunk, "the changeset")
        val before = contents(a) to contents(b)

        val atOnce = runCancellable(CancellingIndicator.atOnce()) { merger().run(changeset, Direction.MERGE, listOf(a, b)) }!!

        println(atOnce.text())
        scenario("Cancelled changeset merge is reported") {
            assertEquals(before, contents(a) to contents(b))
            assertEquals(listOf("cancel-a" to BranchReport.CANCELLED, "cancel-b" to BranchReport.CANCELLED), atOnce.skipped)
            assertEquals(emptyList<String>(), atOnce.switched)
        }

        val duringAFile = runCancellable(CancellingIndicator.onFileOf(a)) { merger().run(changeset, Direction.MERGE, listOf(a, b)) }!!

        println(duringAFile.text())
        scenario("Keyword option restored after a cancel") {
            assertEquals("", session.keywordSubstitution(a.resolve(ONE)), "no sticky -kk after the cancel")
            assertEquals(listOf("cancel-a" to ChangesetMerger.PARTLY_MERGED), duringAFile.cancelled)
            assertEquals(listOf("cancel-b" to BranchReport.CANCELLED), duringAFile.skipped)
        }
    }

    // --- Branch changesets (branch-changeset-merge design decisions 3, 4, 9, 10) ---

    // Review focus 1: one.txt is committed on the trunk before branching, so its branch revisions are 1.2.2.n.
    @Test
    @DisplayName("Branch changeset merged into the trunk; Later branch changeset merged alone")
    fun branchChangesetMergedIntoTheTrunk() {
        val module = module("brtrunk", one = lines())
        val trunk = copy(module, "brtrunk-trunk")
        edit(trunk, ONE, lines(3 to "L3 trunk"), "a trunk edit")
        session.branch(module, "BR_FIX")
        val branch = branchRoot(module, "brtrunk-br", "BR_FIX")
        edit(branch, ONE, lines(1 to "L1 branch", 3 to "L3 trunk"), "the first branch changeset")
        Thread.sleep(PAUSE)
        edit(branch, ONE, lines(1 to "L1 branch", 3 to "L3 trunk", 5 to "L5 branch"), "the second branch changeset")
        Thread.sleep(PAUSE)
        edit(trunk, ONE, lines(3 to "L3 later"), "a later trunk edit")
        val a = copy(module, "brtrunk-a")
        val b = copy(module, "brtrunk-b")
        val headerBefore = text(a, ONE).lines().first()
        val revisionBefore = session.revision(a.resolve(ONE))

        val first = merger().run(changeset(branch, "the first branch changeset"), Direction.MERGE, listOf(a))!!
        val second = merger().run(changeset(branch, "the second branch changeset"), Direction.MERGE, listOf(b))!!

        println(first.text())
        println(second.text())
        assertTrue(headerBefore.startsWith("\$Header: ") && headerBefore.contains(revisionBefore), headerBefore)
        assertEquals(lines(1 to "L1 branch", 3 to "L3 later").lines().drop(1), text(a, ONE).lines().drop(1))
        assertEquals(lines(3 to "L3 later", 5 to "L5 branch").lines().drop(1), text(b, ONE).lines().drop(1))
        for ((root, report) in listOf(a to first, b to second)) {
            assertTrue(report.conflicts.isEmpty() && report.failed.isEmpty() && report.skipped.isEmpty(), report.text())
            assertEquals("", session.keywordSubstitution(root.resolve(ONE)), "no sticky keyword option is left")
            assertEquals(BranchState.TRUNK, BranchState.read(root))
            assertEquals(listOf(root.resolve(ONE)), changed(root), "the merged file is shown as modified")
        }
    }

    @Test
    @DisplayName("Branch changeset merged into another branch")
    fun branchChangesetMergedIntoAnotherBranch() {
        val module = module("brother", one = lines())
        val trunk = copy(module, "brother-trunk")
        edit(trunk, ONE, lines(3 to "L3 trunk"), "a trunk edit")
        session.branch(module, "BR_FIX")
        session.branch(module, "BR_OTHER")
        val branch = branchRoot(module, "brother-br", "BR_FIX")
        edit(branch, ONE, lines(1 to "L1 branch", 3 to "L3 trunk"), "the branch changeset")
        val other = branchRoot(module, "brother-other", "BR_OTHER")

        val report = merger().run(changeset(branch, "the branch changeset"), Direction.MERGE, listOf(other))!!

        println(report.text())
        assertTrue(report.conflicts.isEmpty() && report.failed.isEmpty() && report.skipped.isEmpty(), report.text())
        assertEquals(lines(1 to "L1 branch", 3 to "L3 trunk").lines().drop(1), text(other, ONE).lines().drop(1))
        assertEquals(listOf(other.resolve(ONE)), changed(other), "an uncommitted modification")
        assertEquals(BranchState(BranchKind.BRANCH, "BR_OTHER"), BranchState.read(other))
        assertEquals("BR_OTHER", session.stickyTag(other.resolve(ONE)))
    }

    // Review focus 4: new.txt (1.1.2.1, dead trunk 1.1) has no entry before the join, so it gets no keyword option;
    // one.txt is the imported file, removed as 1.1.1.1.2.1.
    @Test
    @DisplayName("File added on a branch merged; File removed on a branch merged")
    fun fileAddedOnABranchMergedFileRemovedOnABranchMerged() {
        val module = module("bradd")
        session.branch(module, "BR_FIX")
        val branch = branchRoot(module, "bradd-br", "BR_FIX")
        addAndRemove(branch, "the branch changeset")
        val trunk = copy(module, "bradd-trunk")

        val report = merger().run(changeset(branch, "the branch changeset"), Direction.MERGE, listOf(trunk))!!

        println(report.text())
        assertTrue(report.conflicts.isEmpty() && report.failed.isEmpty() && report.skipped.isEmpty(), report.text())
        assertEquals("new\n", text(trunk, NEW))
        assertEquals("0", session.revision(trunk.resolve(NEW)), "scheduled for addition")
        assertEquals("", session.keywordSubstitution(trunk.resolve(NEW)), "no keyword option")
        assertFalse(Files.exists(trunk.resolve(ONE)))
        assertTrue(session.revision(trunk.resolve(ONE)).startsWith("-"), "scheduled for removal")
    }

    // Review focus 2: the undo of new.txt joins -j 1.1.2.1 -j 1.1, the dead revision the Repository view hides.
    @Test
    @DisplayName("File added on a branch undone; File removed on a branch undone")
    fun fileAddedOnABranchUndoneFileRemovedOnABranchUndone() {
        val module = module("brundoadd")
        session.branch(module, "BR_FIX")
        val branch = branchRoot(module, "brundoadd-br", "BR_FIX")
        addAndRemove(branch, "the branch changeset")

        val report = merger().run(changeset(branch, "the branch changeset"), Direction.UNDO, listOf(branch))!!

        println(report.text())
        assertTrue(report.conflicts.isEmpty() && report.failed.isEmpty() && report.skipped.isEmpty(), report.text())
        assertFalse(Files.exists(branch.resolve(NEW)))
        assertTrue(session.revision(branch.resolve(NEW)).startsWith("-"), "scheduled for removal")
        assertEquals("one\n", text(branch, ONE))
        assertEquals("0", session.revision(branch.resolve(ONE)), "scheduled for addition")
    }

    @Test
    @DisplayName("Branch change undone with a later branch edit kept")
    fun branchChangeUndoneWithALaterBranchEditKept() {
        val module = module("brundo", one = lines())
        session.branch(module, "BR_FIX")
        val branch = branchRoot(module, "brundo-br", "BR_FIX")
        edit(branch, ONE, lines(1 to "L1 changeset"), "the branch changeset")
        Thread.sleep(PAUSE)
        edit(branch, ONE, lines(1 to "L1 changeset", 5 to "L5 later"), "a later branch edit")
        assertTrue(text(branch, ONE).startsWith("\$Header: "), "the header is expanded")

        val report = merger().run(changeset(branch, "the branch changeset"), Direction.UNDO, listOf(branch))!!

        println(report.text())
        assertTrue(report.conflicts.isEmpty() && report.failed.isEmpty() && report.skipped.isEmpty(), report.text())
        assertEquals(lines(5 to "L5 later").lines().drop(1), text(branch, ONE).lines().drop(1))
        assertEquals("", session.keywordSubstitution(branch.resolve(ONE)))
    }

    // Review focus 3: not skipped, not failed, and the header is expanded again.
    @Test
    @DisplayName("Branch changeset undone where it is absent")
    fun branchChangesetUndoneWhereItIsAbsent() {
        val module = module("brabsent", one = lines())
        session.branch(module, "BR_FIX")
        val branch = branchRoot(module, "brabsent-br", "BR_FIX")
        edit(branch, ONE, lines(1 to "L1 changeset"), "the branch changeset")
        val trunk = copy(module, "brabsent-trunk")
        val before = text(trunk, ONE)

        val report = merger().run(changeset(branch, "the branch changeset"), Direction.UNDO, listOf(trunk))!!

        println(report.text())
        assertEquals(before, text(trunk, ONE))
        assertTrue(text(trunk, ONE).startsWith("\$Header: "), "the header is expanded")
        assertEquals(emptyList<Path>(), changed(trunk), "the file is not modified")
        report.notes.single { it.startsWith("Not changed: brabsent-trunk/$ONE") }
        assertTrue(report.conflicts.isEmpty() && report.failed.isEmpty() && report.skipped.isEmpty(), report.text())
    }

    // --- Fixtures ---

    /** A working copy of [module] named [name], switched to [branch]. */
    private fun branchRoot(module: String, name: String, branch: String): Path {
        val root = copy(module, name)
        session.updateWith(project.get(), root, UpdateOptions(branch = branch))
        refreshed(project.get())
        return root
    }

    /** A trunk root of module `<prefix>-m` with [lines] in [ONE], and the changeset that changed L2 from another copy. */
    private fun trunkWithChangeset(prefix: String): Pair<Path, CvsChangeList> {
        val module = module(prefix, one = lines())
        val root = copy(module, "$prefix-m")
        val trunk = copy(module, "$prefix-trunk")
        edit(trunk, ONE, lines(2 to "L2 changeset"), "the changeset")
        refreshed(project.get())
        return root to changeset(trunk, "the changeset")
    }

    /** Every working file of [root] with its content. */
    private fun contents(root: Path): Map<Path, String> = session.workingFiles(root).associateWith { TestData.text(it, Charsets.UTF_8) }

    private fun merger() = ChangesetMerger(project.get(), prompts)

    /** `$Header$` and lines `L1`..`L5`, with [changes] (line number → text) in place of the numbered lines. */
    private fun lines(vararg changes: Pair<Int, String>): String {
        val replaced = changes.toMap()
        return (listOf("\$Header\$") + (1..5).map { replaced[it] ?: "L$it" }).joinToString("\n", postfix = "\n")
    }

    /**
     * Module `<prefix>-m` with [ONE] ([one]) and [TWO] (`two\n`), and with [binary] also [BIN] as a `-kb` file,
     * imported into the server; returns its name.
     */
    private fun module(prefix: String, one: String = "one\n", binary: Boolean = false): String {
        val module = "$prefix-m"
        val seed = session.newDirectory("$module-seed")
        TestData.write(seed.resolve(ONE), one.toByteArray())
        TestData.write(seed.resolve(TWO), "two\n".toByteArray())
        if (binary) TestData.write(seed.resolve(BIN), byteArrayOf(0, 1, 2, 3, 4))
        session.importModule("alice", seed, module, binaryExtensions = if (binary) listOf("bin") else emptyList())
        return module
    }

    /** The files of [root] the IDE's change list shows as changed. */
    private fun changed(root: Path): List<Path> = LocalChanges.files(project.get(), listOf(root))[root].orEmpty().sorted()

    /** A working copy of [module] checked out as alice into a folder named [name], mapped to CVS. */
    private fun copy(module: String, name: String): Path {
        val checkedOut = session.checkout("alice", module, session.newDirectory("$name-wc"))
        val root = Files.move(checkedOut, checkedOut.resolveSibling(name))
        session.mapToCvs(project.get(), root)
        refreshed(project.get())
        // The import's own revisions must lie in an earlier second than the first commit of the test.
        Thread.sleep(PAUSE)
        return root
    }

    /** A working copy of a new module `<prefix>-m`, checked out as alice and mapped to CVS. */
    private fun root(prefix: String, one: String = "one\n", binary: Boolean = false): Path =
        copy(module(prefix, one, binary), "$prefix-m")

    private fun module(root: Path): String = Files.readString(root.resolve("CVS/Repository")).trim().substringAfterLast('/')

    private fun name(root: Path) = root.fileName.toString()

    private fun edit(root: Path, file: String, content: String, message: String) {
        TestData.edit(root.resolve(file), content.toByteArray())
        session.commit(project.get(), listOf(root.resolve(file)), message)
    }

    /**
     * Commits, as one changeset with [message], [NEW] added (`new\n`) and [ONE] removed in [root] (a file of the root
     * folder: the commit prunes an emptied subfolder).
     */
    private fun addAndRemove(root: Path, message: String) {
        TestData.write(root.resolve(NEW), "new\n".toByteArray())
        BranchFixtures.virtualFile(root).refresh(false, true)
        session.add(project.get(), root.resolve(NEW))
        session.commit(project.get(), listOf(root.resolve(NEW)), message)
        session.removeAndCommit(project.get(), root.resolve(ONE), message)
    }

    private fun changeset(root: Path, message: String): CvsChangeList =
        session.changesets(project.get(), root).single { it.comment.trim() == message }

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
