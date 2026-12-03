package by.devlab.cvs.branches

import by.devlab.cvs.CvsTestSession
import by.devlab.cvs.branches.BranchFixtures.refreshed
import com.intellij.cvsSupport2.CvsVcs2
import com.intellij.openapi.project.Project
import com.intellij.openapi.vcs.changes.ChangeListManager
import com.intellij.openapi.vcs.update.FileGroup
import com.intellij.openapi.vcs.update.UpdatedFiles
import com.intellij.testFramework.junit5.TestApplication
import com.intellij.testFramework.junit5.fixture.projectFixture
import com.intellij.testFramework.junit5.fixture.tempPathFixture
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.junit.jupiter.api.extension.RegisterExtension
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Manual probe of the post-update refresh (not part of the suite): runs only with `LIBRECVS_PERF=true`. Checks out a
 * module of [DIRS] × [FILES_PER_DIR] files from the throwaway server, then, [ROUNDS] times each, changes [CHANGED]
 * files on disk and times the whole-root refresh ([CvsRunner.refresh]) against the refresh of what an update reporting
 * those files touched ([CvsRunner.refreshUpdated]), each until the change list has taken the changes in
 * (targeted-post-update-refresh). Prints the times.
 */
@TestApplication
@EnabledIfEnvironmentVariable(named = "LIBRECVS_PERF", matches = "true")
class PostUpdateRefreshProbe {

    companion object {
        @JvmField
        @RegisterExtension
        val session = CvsTestSession()

        val DIRS = System.getenv("LIBRECVS_PERF_DIRS")?.toInt() ?: 100
        val FILES_PER_DIR = System.getenv("LIBRECVS_PERF_FILES")?.toInt() ?: 100
        const val CHANGED = 10
        const val ROUNDS = 3
    }

    private val project = projectFixture(tempPathFixture(), openAfterCreation = true)

    @Test
    fun refreshSpeed() {
        session.useEncoding(Charsets.UTF_8)
        val seed = session.newDirectory("refresh-seed")
        repeat(DIRS) { d ->
            val dir = Files.createDirectories(seed.resolve("dir$d"))
            repeat(FILES_PER_DIR) { f -> Files.writeString(dir.resolve("file$f.txt"), "dir $d file $f\n") }
        }
        session.importModule("alice", seed, "refresh")
        val root = session.checkout("alice", "refresh", session.newDirectory("refresh-wc"))
        session.mapToCvs(project.get(), root)
        refreshed(project.get())
        awaitChangeList(project.get())
        println("PERF working copy: ${DIRS * FILES_PER_DIR} files in $DIRS folders")

        val whole = ArrayList<Long>()
        val targeted = ArrayList<Long>()
        repeat(ROUNDS) { round ->
            val changedWhole = change(root, "whole $round")
            whole += timed { CvsRunner.refresh(project.get(), root) }
            val changedTargeted = change(root, "targeted $round")
            targeted += timed { CvsRunner.refreshUpdated(project.get(), root, reported(changedTargeted)) }
            check(changedWhole.isNotEmpty())
        }
        println("PERF whole-root refresh + change list (ms): $whole")
        println("PERF targeted refresh + change list (ms): $targeted")
        println("PERF refresh call alone, whole/targeted alternating (ms): $refreshOnly")
        val started = System.nanoTime()
        val admin = CvsRunner.adminFolders(root).size
        println("PERF walk of the CVS folders: $admin folders in ${(System.nanoTime() - started) / 1_000_000} ms")
    }

    /** Rewrites [CHANGED] files spread over the root with [text]; returns them. */
    private fun change(root: Path, text: String): List<Path> =
        (0 until CHANGED).map { i -> root.resolve("dir${i * DIRS / CHANGED}/file$i.txt").also { Files.writeString(it, "$text\n") } }

    /** An update result reporting [files] as updated. */
    private fun reported(files: List<Path>): UpdatedFiles = UpdatedFiles.create().also { updated ->
        val group = updated.getGroupById(FileGroup.UPDATED_ID)!!
        files.forEach { group.add(it.toString(), CvsVcs2.getKey(), null) }
    }

    /** The milliseconds [refresh] and the change list's following update take. */
    private fun timed(refresh: () -> Unit): Long {
        val started = System.nanoTime()
        refresh()
        refreshOnly += (System.nanoTime() - started) / 1_000_000
        awaitChangeList(project.get())
        return (System.nanoTime() - started) / 1_000_000
    }

    /** The milliseconds of each refresh call alone, in the order of the calls (whole, targeted, whole, ...). */
    private val refreshOnly = ArrayList<Long>()

    private fun awaitChangeList(project: Project) {
        val done = CountDownLatch(1)
        ChangeListManager.getInstance(project).invokeAfterUpdate(false) { done.countDown() }
        check(done.await(10, TimeUnit.MINUTES)) { "the change list did not update" }
    }
}
