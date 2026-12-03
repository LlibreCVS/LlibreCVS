package by.devlab.cvs.changeset

import by.devlab.cvs.CvsTestSession
import by.devlab.cvs.CvsTestSession.UpdateOptions
import by.devlab.cvs.TestData
import by.devlab.cvs.branches.BranchFixtures
import by.devlab.cvs.branches.BranchFixtures.refreshed
import by.devlab.cvs.branches.TestPrompts
import by.devlab.cvs.changeset.ChangesetJoins.Direction
import com.intellij.cvsSupport2.changeBrowser.CvsChangeList
import com.intellij.cvsSupport2.connections.CvsRootParser
import com.intellij.testFramework.junit5.TestApplication
import com.intellij.testFramework.junit5.fixture.projectFixture
import com.intellij.testFramework.junit5.fixture.tempPathFixture
import org.junit.jupiter.api.Assertions.assertEquals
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

    // --- Fixtures ---

    private fun merger() = ChangesetMerger(project.get(), prompts)

    /** Module `<prefix>-m` with [ONE] and [TWO] (`one\n`, `two\n`) imported into the server; returns its name. */
    private fun module(prefix: String): String {
        val module = "$prefix-m"
        val seed = session.newDirectory("$module-seed")
        TestData.write(seed.resolve(ONE), "one\n".toByteArray())
        TestData.write(seed.resolve(TWO), "two\n".toByteArray())
        session.importModule("alice", seed, module)
        return module
    }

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
    private fun root(prefix: String): Path = copy(module(prefix), "$prefix-m")

    private fun module(root: Path): String = Files.readString(root.resolve("CVS/Repository")).trim().substringAfterLast('/')

    private fun name(root: Path) = root.fileName.toString()

    private fun edit(root: Path, file: String, content: String, message: String) {
        TestData.edit(root.resolve(file), content.toByteArray())
        session.commit(project.get(), listOf(root.resolve(file)), message)
    }

    private fun changeset(root: Path, message: String): CvsChangeList =
        session.changesets(project.get(), root).single { it.comment.trim() == message }

    private fun text(root: Path, file: String) = TestData.text(root.resolve(file), Charsets.UTF_8)
}
