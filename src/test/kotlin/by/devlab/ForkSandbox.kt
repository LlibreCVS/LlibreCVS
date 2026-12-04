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
 * the directories and their caches reused across runs. Outside a Gradle test worker it changes nothing. The log split
 * is partial: the IntelliJ test framework's own listener reads the log path first, so `idea.log` of both forks stays
 * in the shared log directory (decision 12).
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

        /** Redirects this JVM's IDE directories once (decision 14); later launcher sessions keep the first slot. */
        @Synchronized
        fun configure(properties: Properties) {
            if (held == null) held = redirect(properties, ::claimSlot)
        }

        /**
         * In a Gradle test worker, claims a slot with [claim] and appends `-slotN` to the system and log paths;
         * returns the slot's lock, or null (nothing changed) outside a worker or without a system path.
         */
        fun redirect(properties: Properties, claim: (Path) -> Pair<Int, FileLock>): FileLock? {
            if (properties.getProperty("org.gradle.test.worker") == null) return null
            val system = properties.getProperty(SYSTEM_PATH) ?: return null
            val (slot, lock) = claim(Path.of(system))
            properties.setProperty(SYSTEM_PATH, "$system-slot$slot")
            properties.getProperty(LOG_PATH)?.let { properties.setProperty(LOG_PATH, "$it-slot$slot") }
            return lock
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
                } catch (e: Throwable) {
                    channel.close()
                    throw e
                }
                if (lock != null) return slot to lock
                channel.close()
                slot++
            }
        }
    }
}
