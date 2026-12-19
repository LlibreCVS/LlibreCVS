package by.devlab.cvs

import com.intellij.cvsSupport2.checkinProject.CvsCheckinEnvironment
import com.intellij.cvsSupport2.cvshandlers.CommandCvsHandler
import com.intellij.openapi.fileTypes.FileTypeManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.vcs.changes.Change
import com.intellij.openapi.vcs.changes.CommitContext
import com.intellij.openapi.vcs.changes.CurrentContentRevision
import com.intellij.openapi.vcs.changes.committed.CommittedChangesCache
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.testFramework.junit5.TestApplication
import com.intellij.testFramework.junit5.fixture.projectFixture
import com.intellij.testFramework.junit5.fixture.tempPathFixture
import com.intellij.vcsUtil.VcsUtil
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.RegisterExtension
import java.nio.file.Files
import java.nio.file.Path

/**
 * Capability cvs-operations, requirement "Update removes the files another user removed": `alice` works in copy A
 * (project A, whose Incoming is read from the platform's committed-changes cache), `bob` in copy B (project B).
 */
@TestApplication
class UpdateRemovalTest {

    companion object {
        @JvmField
        @RegisterExtension
        val session = CvsTestSession()
    }

    private val projectA = projectFixture(tempPathFixture(), openAfterCreation = true)
    private val projectB = projectFixture(tempPathFixture(), openAfterCreation = true)

    @Test
    @DisplayName("Update removes a file the IDE ignores")
    fun updateRemovesAFileTheIdeIgnores() {
        val (a, b) = twoWorkingCopies("removal-ignored")
        val ds = b.resolve("web/css/.DS_Store")
        val txt = b.resolve("web/a.txt")
        addAndCommit(listOf(ds, txt), "bob adds junk")
        session.update(projectA.get(), a)
        refreshIncoming()
        assertTrue(Files.isRegularFile(a.resolve("web/css/.DS_Store")))
        assertTrue(FileTypeManager.getInstance().isFileIgnored(".DS_Store"), "the IDE must ignore .DS_Store for this test")

        removeAndCommit(listOf(ds, txt), "bob removes junk")
        session.update(projectA.get(), a)

        for (path in listOf("web/css/.DS_Store", "web/a.txt")) {
            val file = a.resolve(path)
            assertFalse(Files.exists(file), "$path is still in the working copy")
            assertFalse(entries(file).any { it.startsWith("/${file.fileName}/") }, "$path is still in CVS/Entries")
        }
        refreshIncoming()
        assertFalse("bob removes junk" in incoming(), "Incoming: ${incoming()}")
    }

    @Test
    @DisplayName("Update keeps a locally edited file the repository removed")
    fun updateKeepsALocallyEditedFileTheRepositoryRemoved() {
        val (a, b) = twoWorkingCopies("removal-edited")
        val ds = b.resolve("web/.DS_Store")
        val txt = b.resolve("web/b.txt")
        addAndCommit(listOf(ds, txt), "bob adds files")
        session.update(projectA.get(), a)
        refreshIncoming()
        TestData.edit(a.resolve("web/.DS_Store"), "alice's edit\n".toByteArray())
        TestData.edit(a.resolve("web/b.txt"), "alice's edit\n".toByteArray())

        removeAndCommit(listOf(ds, txt), "bob removes files")
        session.updateWith(projectA.get(), a)

        for (path in listOf("web/.DS_Store", "web/b.txt")) {
            assertEquals("alice's edit\n", TestData.text(a.resolve(path), Charsets.UTF_8), path)
        }
        refreshIncoming()
        assertTrue("bob removes files" in incoming(), "Incoming: ${incoming()}")
    }

    @Test
    @DisplayName("Removal of a file the working copy does not have is not incoming")
    fun removalOfAFileTheWorkingCopyDoesNotHaveIsNotIncoming() {
        val (a, b) = twoWorkingCopies("removal-absent")
        val ds = b.resolve("web/js/.DS_Store")
        val txt = b.resolve("web/js/c.txt")
        addAndCommit(listOf(ds, txt), "bob adds scripts")
        removeAndCommit(listOf(ds, txt), "bob removes scripts")
        TestData.write(a.resolve("web/js/.DS_Store"), "alice's own\n".toByteArray())
        LocalFileSystem.getInstance().refreshAndFindFileByNioFile(a.resolve("web/js/.DS_Store"))

        refreshIncoming()

        val incoming = incoming()
        assertFalse("bob adds scripts" in incoming, "Incoming: $incoming")
        assertFalse("bob removes scripts" in incoming, "Incoming: $incoming")
    }

    @Test
    @DisplayName("Unapplied removal stays incoming")
    fun unappliedRemovalStaysIncoming() {
        val (a, b) = twoWorkingCopies("removal-unapplied")
        // A committed file (1.1), not an imported one: the platform takes the removal of a file still at its import
        // revision (1.1.1.1, above the removal's 1.1) for a later re-add and never lists it.
        val d = b.resolve("web/d.txt")
        addAndCommit(listOf(d), "bob adds d")
        session.update(projectA.get(), a)
        refreshIncoming()

        removeAndCommit(listOf(d), "bob removes d")
        refreshIncoming()

        assertTrue("bob removes d" in incoming(), "Incoming: ${incoming()}")
    }

    /**
     * Imports a module, checks it out as `alice` (A, project A) and `bob` (B, project B), and fills the committed-changes
     * cache of project A with the import, so that later commits arrive as incoming.
     */
    private fun twoWorkingCopies(module: String): Pair<Path, Path> {
        val seed = session.newDirectory("$module-seed")
        TestData.write(seed.resolve("web/keep.txt"), "keep\n".toByteArray())
        TestData.write(seed.resolve("web/css/site.css"), "body {}\n".toByteArray())
        TestData.write(seed.resolve("web/js/keep.js"), "// keep\n".toByteArray())
        session.importModule("alice", seed, module)
        val a = session.checkout("alice", module, session.newDirectory("$module-a"))
        val b = session.checkout("bob", module, session.newDirectory("$module-b"))
        session.mapToCvs(projectA.get(), a)
        session.mapToCvs(projectB.get(), b)
        refreshIncoming()
        return a to b
    }

    private fun addAndCommit(files: List<Path>, message: String) {
        files.forEach { TestData.write(it, "${it.fileName} by bob\n".toByteArray()) }
        session.add(projectB.get(), *files.toTypedArray())
        session.commit(projectB.get(), files, message)
    }

    /** Deletes [files] from bob's copy, schedules their removal and commits them as one changeset. */
    private fun removeAndCommit(files: List<Path>, message: String) {
        val project: Project = projectB.get()
        files.forEach { Files.delete(it) }
        files.map { it.parent }.distinct().forEach { LocalFileSystem.getInstance().refreshAndFindFileByNioFile(it)?.refresh(false, true) }
        session.run(CommandCvsHandler.createRemoveFilesHandler(project, files.map { it.toFile() }), project)
        val changes = files.map { Change(CurrentContentRevision(VcsUtil.getFilePath(it.toFile(), false)), null) }
        CvsCheckinEnvironment(project).commit(changes, message, CommitContext(), mutableSetOf())?.firstOrNull()?.let { throw it }
    }

    /** What the IDE does when it looks for new commits: loads them into the cache and works out which are incoming. */
    private fun refreshIncoming() {
        val cache = CommittedChangesCache.getInstance(projectA.get())
        cache.refreshAllCaches()
        cache.refreshIncomingChanges()
    }

    /** The comments of the changesets the Incoming tab of project A lists. */
    private fun incoming(): List<String> =
        CommittedChangesCache.getInstance(projectA.get()).loadIncomingChanges(false).map { it.comment.trim() }

    private fun entries(file: Path): List<String> =
        Files.readAllLines(file.resolveSibling("CVS").resolve("Entries"))
}
