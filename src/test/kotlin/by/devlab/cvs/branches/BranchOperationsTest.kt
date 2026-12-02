package by.devlab.cvs.branches

import com.intellij.notification.NotificationType
import com.intellij.openapi.vcs.ProjectLevelVcsManager
import com.intellij.testFramework.junit5.TestApplication
import com.intellij.testFramework.junit5.fixture.projectFixture
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Capability cvs-branch-popup, requirements "Branch operations wait for the IDE's VCS operations" and "Unexpected failure
 * of a branch operation is reported": the project's branch-operation runner with plain operations, no CVS involved.
 */
@TestApplication
class BranchOperationsTest {

    private val project = projectFixture(openAfterCreation = true)

    @Test
    @DisplayName("Unexpected failure reported")
    fun unexpectedFailureReported() {
        val operations = BranchOperations.getInstance(project.get())

        val (_, notification) = BranchFixtures.notified(project.get()) {
            operations.queue("Switching to BR_RELEASE") { throw IllegalStateException("disk gone") }
        }

        println(notification.content)
        assertEquals(NotificationType.ERROR, notification.type)
        assertEquals(
            "Switching to BR_RELEASE failed: disk gone. Roots handled before the failure may already be changed.",
            notification.content,
        )
        awaitIdle(operations)
        val next = CompletableFuture<Unit>()
        assertTrue(operations.queueIfIdle("Next") { next.complete(Unit) }, "a new branch operation can start")
        next.get(60, TimeUnit.SECONDS)
        awaitIdle(operations)
    }

    @Test
    @DisplayName("Branch operation refused during an IDE update")
    fun branchOperationRefusedDuringAnIdeUpdate() {
        val operations = BranchOperations.getInstance(project.get())
        val vcs = ProjectLevelVcsManager.getInstance(project.get())
        val ran = AtomicBoolean()
        vcs.startBackgroundVcsOperation()
        try {
            val (_, notification) = BranchFixtures.notified(project.get()) {
                operations.queue("Switching to BR_RELEASE") { ran.set(true) }
            }
            val text = "${notification.title}\n${notification.content}"
            println(text)
            assertTrue(text.contains("Another VCS operation is running"), text)
            assertFalse(operations.isRunning)
            assertFalse(operations.queueIfIdle("Moving CVS merge points") { ran.set(true) })
        } finally {
            vcs.stopBackgroundVcsOperation()
        }
        assertFalse(ran.get(), "the switch changes nothing")
    }

    private fun awaitIdle(operations: BranchOperations) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(60)
        while (operations.isRunning) {
            check(System.nanoTime() < deadline) { "the branch operation did not end" }
            Thread.sleep(20)
        }
    }
}
