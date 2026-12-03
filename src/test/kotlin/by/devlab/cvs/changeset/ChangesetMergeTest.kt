package by.devlab.cvs.changeset

import by.devlab.cvs.CvsTestSession
import by.devlab.cvs.CvsTestSession.UpdateOptions
import by.devlab.cvs.TestData
import by.devlab.cvs.branches.BranchFixtures
import by.devlab.cvs.branches.BranchFixtures.refreshed
import by.devlab.cvs.branches.BranchKind
import by.devlab.cvs.branches.BranchState
import by.devlab.cvs.branches.LocalChanges
import by.devlab.cvs.branches.TestPrompts
import by.devlab.cvs.changeset.ChangesetJoins.Direction
import com.intellij.cvsSupport2.changeBrowser.CvsChangeList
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
        const val PAUSE = 2_100L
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
        edit(b, ONE, "one, changeset\n", "the changeset")
        session.tag(module, "RELEASE_1", "1.1.1.1")
        session.updateWith(project.get(), a, UpdateOptions(branch = "RELEASE_1"))
        refreshed(project.get())

        val plan = merger().plan(changeset(b, "the changeset"), Direction.MERGE, listOf(a, b))

        assertEquals(listOf("module-a" to "not on the trunk or a branch", "module-b" to null), plan.map { it.name to it.skip })
        assertEquals(listOf(b.resolve(ONE)), plan[1].files.map { it.file })

        val report = merger().run(changeset(b, "the changeset"), Direction.MERGE, listOf(a, b))!!

        println(report.text())
        assertEquals("one\n", text(a, ONE))
        assertEquals(listOf("module-a" to ChangesetMerger.NOT_ON_TRUNK_OR_BRANCH), report.skipped)
        assertEquals(listOf("module-b"), report.switched)
    }

    @Test
    @DisplayName("Root without the changeset's files is skipped")
    fun rootWithoutTheChangesetsFilesIsSkipped() {
        val a = root("nofiles-a")
        val b = root("nofiles-b")
        edit(a, ONE, "one, changeset\n", "the changeset")

        val plan = merger().plan(changeset(a, "the changeset"), Direction.MERGE, listOf(a, b))

        assertEquals(listOf(name(a) to null, name(b) to ChangesetMerger.NO_FILES), plan.map { it.name to it.skip })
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

        val plan = merger().plan(changeset(source, "the changeset"), Direction.MERGE, listOf(target)).single()

        assertEquals(null, plan.skip)
        assertEquals(listOf("nofolder-target/newdir/new.txt" to ChangesetMerger.NO_FOLDER), plan.skippedFiles)
        assertEquals(listOf(target.resolve(ONE)), plan.files.map { it.file })
    }

    // Review focus 1.
    @Test
    @DisplayName("changeset over two modules maps each file to its root")
    fun changesetOverTwoModulesMapsEachFileToItsRoot() {
        val a = root("map-a")
        val b = root("map-b")
        val revisions = listOf(
            CvsChangeList.FileRevision("${module(a)}/$ONE", "1.2", false, 0),
            CvsChangeList.FileRevision("${module(a)}/$TWO", "1.2", false, 0),
            CvsChangeList.FileRevision("${module(b)}/x.txt", "1.2", false, 0),
        )

        val plan = merger().plan(revisions, Direction.MERGE, listOf(a, b))

        assertEquals(listOf(a.resolve(ONE), a.resolve(TWO)), plan[0].files.map { it.file })
        assertEquals(listOf(b.resolve("x.txt")), plan[1].files.map { it.file })
    }

    // Review focus 2.
    @Test
    @DisplayName("absolute CVS/Repository maps the files")
    fun absoluteCvsRepositoryMapsTheFiles() {
        val root = root("absolute")
        val repository = CvsRootParser.valueOf(Files.readString(root.resolve("CVS/Root")).trim(), false).REPOSITORY.trimEnd('/')
        Files.writeString(root.resolve("CVS/Repository"), "$repository/${module(root)}\n")
        val revisions = listOf(CvsChangeList.FileRevision("${module(root)}/$TWO", "1.2", false, 0))

        val plan = merger().plan(revisions, Direction.MERGE, listOf(root)).single()

        assertEquals(listOf(root.resolve(TWO)), plan.files.map { it.file })
    }

    // --- Merge brings exactly the changeset's changes; No sticky keyword option remains ---

    @Test
    @DisplayName("Changeset merged into a branch root; Merge with expanded keywords does not conflict; Keyword option restored after a merge; Keywords expand after the commit")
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
    @DisplayName("Keyword option restored after a conflict")
    fun keywordOptionRestoredAfterAConflict() {
        val module = module("conflict", one = lines())
        session.branch(module, "BR_FIX")
        val a = copy(module, "conflict-a")
        session.updateWith(project.get(), a, UpdateOptions(branch = "BR_FIX"))
        edit(a, ONE, lines(2 to "L2 branch"), "a branch edit")
        val trunk = copy(module, "conflict-trunk")
        edit(trunk, ONE, lines(2 to "L2 changeset"), "the changeset")
        refreshed(project.get())

        val report = merger().run(changeset(trunk, "the changeset"), Direction.MERGE, listOf(a))!!

        println(report.text())
        assertEquals(listOf("conflict-a/$ONE"), report.conflicts)
        assertEquals("", session.keywordSubstitution(a.resolve(ONE)), "the option from before the merge")
    }

    // Review focus 3: CVS answers "already contains the differences"; not a failure, not a conflict.
    @Test
    @DisplayName("Unchanged file keeps expanded keywords; merge of a changeset already present")
    fun unchangedFileKeepsExpandedKeywords() {
        val root = root("present", one = lines())
        edit(root, ONE, lines(2 to "L2 changeset"), "the changeset")
        assertEquals(emptyList<Path>(), changed(root))

        val report = merger().run(changeset(root, "the changeset"), Direction.MERGE, listOf(root))!!

        println(report.text())
        assertEquals(lines(2 to "L2 changeset").lines().drop(1), text(root, ONE).lines().drop(1))
        assertTrue(text(root, ONE).startsWith("\$Header: "), "the header is expanded")
        assertEquals("", session.keywordSubstitution(root.resolve(ONE)))
        assertEquals(emptyList<Path>(), changed(root), "the file is not modified")
        assertTrue(report.conflicts.isEmpty() && report.failed.isEmpty(), report.text())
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
    }

    // --- Fixtures ---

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
}
