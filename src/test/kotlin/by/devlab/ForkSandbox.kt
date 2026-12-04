package by.devlab

import org.junit.platform.launcher.LauncherSession
import org.junit.platform.launcher.LauncherSessionListener
import java.nio.channels.FileChannel
import java.nio.channels.FileLock
import java.nio.channels.OverlappingFileLockException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption.CREATE
import java.nio.file.StandardOpenOption.WRITE
import java.util.Properties

/**
 * Gives each parallel Gradle test fork its own IDE system and log directory (test-diet-speed, design.md decisions 4,
 * 12 and 14): two IDE instances must never share one index. Registered in
 * `META-INF/services/org.junit.platform.launcher.LauncherSessionListener`, so it runs before the first test class
 * starts the test application. A fork takes the first free slot N by locking `<idea.system.path>-slotN.lock` for its
 * whole life and appends `-slotN` to `idea.system.path` and `idea.log.path`; slots, unlike Gradle worker ids, keep
 * the directories and their caches reused across runs. Outside a Gradle test worker it changes nothing.
 */
class ForkSandbox : LauncherSessionListener {

    override fun launcherSessionOpened(session: LauncherSession) {
        configure(System.getProperties())
    }

    companion object {
        private const val SYSTEM_PATH = "idea.system.path"
        private const val LOG_PATH = "idea.log.path"

        /** The slot lock of this JVM; referenced for the life of the fork so that no other fork takes the slot. */
        private var held: FileLock? = null

        @Synchronized
        fun configure(properties: Properties) {
            if (properties.getProperty("org.gradle.test.worker") == null || held != null) return
            val system = properties.getProperty(SYSTEM_PATH) ?: return
            val (slot, lock) = claimSlot(Path.of(system))
            held = lock
            properties.setProperty(SYSTEM_PATH, "$system-slot$slot")
            properties.getProperty(LOG_PATH)?.let { properties.setProperty(LOG_PATH, "$it-slot$slot") }
        }

        /** Locks the first free `<base>-slotN.lock` (N = 1, 2, ...) and returns N with the lock. */
        fun claimSlot(base: Path): Pair<Int, FileLock> {
            base.toAbsolutePath().parent?.let { Files.createDirectories(it) }
            var slot = 1
            while (true) {
                val channel = FileChannel.open(base.resolveSibling("${base.fileName}-slot$slot.lock"), CREATE, WRITE)
                val lock = try {
                    channel.tryLock()
                } catch (_: OverlappingFileLockException) {
                    null
                }
                if (lock != null) return slot to lock
                channel.close()
                slot++
            }
        }
    }
}
