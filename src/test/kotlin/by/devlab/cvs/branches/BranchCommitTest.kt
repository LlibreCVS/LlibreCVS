package by.devlab.cvs.branches

import by.devlab.cvs.CvsTestSession
import by.devlab.cvs.TestData
import com.intellij.testFramework.junit5.TestApplication
import com.intellij.testFramework.junit5.fixture.projectFixture
import com.intellij.testFramework.junit5.fixture.tempPathFixture
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.RegisterExtension
import java.nio.file.Path

/**
 * Capability cvs-branches, requirements "Commit on a branch" and "Check out a branch": commits go through the
 * plugin's checkin environment from a working copy checked out at the branch; the server is read with the fixture's
 * own `cvs rlog` and with a fresh checkout of the branch through the plugin.
 */
@TestApplication
class BranchCommitTest {

    companion object {
        @JvmField
        @RegisterExtension
        val session = CvsTestSession()

        const val ONE = "один.txt"
        const val TWO = "Папка/два.txt"
    }

    private val project = projectFixture(tempPathFixture(), openAfterCreation = true)

    @Test
    @DisplayName("Commit creates a branch revision; Trunk is untouched by a branch commit; Checkout of a branch")
    fun commitCreatesABranchRevision() {
        val module = "commit-branch"
        val trunk = trunkAt12(module)
        session.branch(module, "BR")
        val a = branchCopy(module, "alice", "BR")
        TestData.edit(a.resolve(ONE), "один на ветке\n".toByteArray())

        session.commit(project.get(), listOf(a.resolve(ONE)), "alice меняет один на ветке")

        val revision = session.revision(a.resolve(ONE))
        // 1.2 is the trunk head the branch starts from; a branch revision has four or more parts.
        assertTrue(revision.startsWith("1.2.") && revision.split('.').size >= 4, "[Commit creates a branch revision] $revision")
        val log = session.server.cvs("rlog", "-r$revision", "$module/$ONE")
        assertTrue(log.lines().any { it == "revision $revision" }, "[Commit creates a branch revision] $log")
        val fresh = session.checkout("bob", module, session.newDirectory("$module-fresh"), tag = "BR")
        assertEquals("один на ветке\n", TestData.text(fresh.resolve(ONE), Charsets.UTF_8), "[Commit creates a branch revision; Checkout of a branch] $ONE")
        assertEquals(revision, session.revision(fresh.resolve(ONE)), "[Commit creates a branch revision] revision of the fresh checkout")
        assertEquals("два\n", TestData.text(fresh.resolve(TWO), Charsets.UTF_8), "[Checkout of a branch] $TWO")
        val files = session.workingFiles(fresh)
        assertEquals(2, files.size, "[Checkout of a branch] $files")
        for (file in files) assertEquals("BR", session.stickyTag(file), "[Checkout of a branch] sticky tag of $file")

        session.update(project.get(), trunk)

        assertEquals("один на стволе\n", TestData.text(trunk.resolve(ONE), Charsets.UTF_8), "[Trunk is untouched by a branch commit] $ONE")
        assertEquals("1.2", session.revision(trunk.resolve(ONE)), "[Trunk is untouched by a branch commit] revision")
        assertEquals("", session.stickyTag(trunk.resolve(ONE)), "[Trunk is untouched by a branch commit] sticky tag")
    }

    /** Imports the module and commits [ONE] once more from bob's trunk working copy, which is returned (head 1.2). */
    private fun trunkAt12(module: String): Path {
        session.useEncoding(Charsets.UTF_8)
        val seed = session.newDirectory("$module-seed")
        TestData.write(seed.resolve(ONE), "один\n".toByteArray())
        TestData.write(seed.resolve(TWO), "два\n".toByteArray())
        session.importModule("bob", seed, module)
        val trunk = session.checkout("bob", module, session.newDirectory("$module-trunk"))
        session.mapToCvs(project.get(), trunk)
        TestData.edit(trunk.resolve(ONE), "один на стволе\n".toByteArray())
        session.commit(project.get(), listOf(trunk.resolve(ONE)), "bob меняет один на стволе")
        assertEquals("1.2", session.revision(trunk.resolve(ONE)))
        return trunk
    }

    private fun branchCopy(module: String, user: String, branch: String): Path {
        val copy = session.checkout(user, module, session.newDirectory("$module-$user"), tag = branch)
        session.mapToCvs(project.get(), copy)
        return copy
    }
}
