package by.devlab.vcs

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir
import org.netbeans.lib.cvsclient.admin.Entries
import org.netbeans.lib.cvsclient.admin.Entry
import com.sun.nio.file.ExtendedOpenOption
import java.io.IOException
import java.nio.channels.SeekableByteChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/** Capability working-copy-detection, requirement "Rewriting CVS/Entries never removes it". */
class EntriesWriteTest {

    @TempDir
    lateinit var directory: Path

    private val entriesFile: Path by lazy {
        Files.createDirectories(directory.resolve("CVS")).resolve("Entries")
    }

    private fun entries(vararg names: String): Entries = Entries().apply {
        names.forEach { addEntry(Entry.createEntryForLine("/$it/1.1/dummy timestamp//")) }
    }

    private fun write(vararg names: String) = entries(*names).write(entriesFile.toFile(), "\n", "UTF-8")

    /** Opens CVS/Entries the way some Windows tools do: without sharing delete, so it cannot be deleted or replaced. */
    private fun lockEntries(): SeekableByteChannel =
        Files.newByteChannel(entriesFile, StandardOpenOption.READ, ExtendedOpenOption.NOSHARE_DELETE)

    private fun content(vararg names: String): String = names.sorted().joinToString("") { "/$it/1.1/dummy timestamp//\n" }

    @Test
    @DisplayName("Entries is never missing while it is rewritten")
    fun entriesIsNeverMissingWhileItIsRewritten() {
        write("first.txt")
        val done = AtomicBoolean(false)
        val checks = AtomicInteger()
        val misses = AtomicInteger()
        val poller = Thread {
            while (!done.get()) {
                checks.incrementAndGet()
                if (!Files.isRegularFile(entriesFile)) misses.incrementAndGet()
            }
        }
        poller.start()
        try {
            repeat(2000) { write(if (it % 2 == 0) "a.txt" else "b.txt", "c.txt") }
        }
        finally {
            done.set(true)
            poller.join()
        }

        assertEquals(0, misses.get(), "CVS/Entries was missing in ${misses.get()} of ${checks.get()} checks")
        assertEquals(content("b.txt", "c.txt"), Files.readString(entriesFile))
    }

    @Test
    @EnabledOnOs(OS.WINDOWS)
    @DisplayName("A briefly locked Entries is replaced after a retry")
    fun aBrieflyLockedEntriesIsReplacedAfterARetry() {
        write("old.txt")
        val reader = lockEntries()
        val closer = Thread {
            Thread.sleep(100)
            reader.close()
        }
        closer.start()
        try {
            write("new.txt")
        }
        finally {
            closer.join()
            reader.close()
        }

        assertEquals(content("new.txt"), Files.readString(entriesFile))
    }

    @Test
    @EnabledOnOs(OS.WINDOWS)
    @DisplayName("A locked Entries keeps its old content")
    fun aLockedEntriesKeepsItsOldContent() {
        write("old.txt")
        lockEntries().use {
            assertThrows(IOException::class.java) { write("new.txt") }
        }

        assertEquals(content("old.txt"), Files.readString(entriesFile))
    }
}
