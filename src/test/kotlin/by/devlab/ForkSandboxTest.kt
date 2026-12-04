package by.devlab

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.channels.FileChannel
import java.nio.channels.FileLock
import java.nio.file.Path
import java.nio.file.StandardOpenOption.CREATE
import java.nio.file.StandardOpenOption.WRITE
import java.util.Properties

/** The per-fork IDE directory of parallel test forks (test-diet-speed, design.md decisions 4, 6 and 14). */
class ForkSandboxTest {

    @TempDir
    lateinit var dir: Path

    private fun hold(base: Path, slot: Int): FileLock {
        val channel = FileChannel.open(base.resolveSibling("${base.fileName}-slot$slot.lock"), CREATE, WRITE)
        return channel.tryLock()!!
    }

    private fun release(lock: FileLock) = lock.channel().close()

    @Test
    @DisplayName("Held slots are skipped")
    fun heldSlotsAreSkipped() {
        val base = dir.resolve("system-test")
        val held = listOf(hold(base, 1), hold(base, 2))
        try {
            val (slot, lock) = ForkSandbox.claimSlot(base)
            release(lock)
            assertEquals(3, slot)
        } finally {
            held.forEach(::release)
        }
    }

    @Test
    @DisplayName("A released slot is reused")
    fun aReleasedSlotIsReused() {
        val base = dir.resolve("system-test")
        val first = hold(base, 1)
        val second = hold(base, 2)
        try {
            release(first)
            val (slot, lock) = ForkSandbox.claimSlot(base)
            release(lock)
            assertEquals(1, slot)
        } finally {
            release(second)
        }
    }

    @Test
    @DisplayName("Outside a Gradle worker nothing changes")
    fun outsideAGradleWorkerNothingChanges() {
        val properties = Properties().apply {
            setProperty("idea.system.path", "C:/sandbox/system-test")
            setProperty("idea.log.path", "C:/sandbox/log-test")
        }

        val lock = ForkSandbox.redirect(properties) { error("no slot may be claimed outside a Gradle worker") }

        assertNull(lock)
        assertEquals("C:/sandbox/system-test", properties.getProperty("idea.system.path"))
        assertEquals("C:/sandbox/log-test", properties.getProperty("idea.log.path"))
    }

    @Test
    @DisplayName("A Gradle worker gets its slot's directories")
    fun aGradleWorkerGetsItsSlotsDirectories() {
        val system = dir.resolve("system-test").toString()
        val log = dir.resolve("log-test").toString()
        val properties = Properties().apply {
            setProperty("org.gradle.test.worker", "7")
            setProperty("idea.system.path", system)
            setProperty("idea.log.path", log)
        }
        val held = hold(Path.of(system), 1)
        try {
            val lock = ForkSandbox.redirect(properties, ForkSandbox::claimSlot)
            release(lock!!)
            assertEquals("$system-slot2", properties.getProperty("idea.system.path"))
            assertEquals("$log-slot2", properties.getProperty("idea.log.path"))
        } finally {
            release(held)
        }
    }
}
