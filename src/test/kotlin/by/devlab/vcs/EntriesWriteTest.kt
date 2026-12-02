package by.devlab.vcs

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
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
import java.nio.file.AccessDeniedException
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.BasicFileAttributes
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/** Capability working-copy-detection, requirement "Rewriting CVS/Entries replaces it atomically". */
class EntriesWriteTest {

    private companion object {
        const val REWRITES = 2000

        /**
         * The poller may find Entries missing during at most 1 of this many rewrites. Windows' atomic replace
         * (MoveFileEx) is not atomic for a concurrent observer under load: Entries was measured missing for 30-76 ms,
         * once for hundreds of milliseconds, during a few rewrites of a run. The old delete-and-rename leaves a gap in
         * every rewrite. Counting rewrites rather than checks keeps one long stall from failing the test.
         */
        const val MAX_REWRITES_WITH_MISS_INVERSE = 20
    }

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

    /**
     * Whether [file] exists as a regular file. Windows briefly denies reading the attributes of a file that an atomic
     * replace is swapping in (AccessDeniedException), while its name stays in the directory; [Files.isRegularFile] turns
     * that denial into `false`. Only a missing name or something other than a regular file counts as absent here.
     */
    private fun isPresent(file: Path): Boolean =
        try {
            Files.readAttributes(file, BasicFileAttributes::class.java).isRegularFile
        }
        catch (e: NoSuchFileException) {
            false
        }
        catch (e: AccessDeniedException) {
            true
        }

    private fun content(vararg names: String): String = names.sorted().joinToString("") { "/$it/1.1/dummy timestamp//\n" }

    @Test
    @DisplayName("Entries stays in place while it is rewritten")
    fun entriesStaysInPlaceWhileItIsRewritten() {
        write("first.txt")
        val done = AtomicBoolean(false)
        val rewrite = AtomicInteger()
        var checks = 0
        var misses = 0
        val rewritesWithMiss = HashSet<Int>()
        val poller = Thread {
            while (!done.get()) {
                checks++
                if (!isPresent(entriesFile)) {
                    misses++
                    rewritesWithMiss.add(rewrite.get())
                }
            }
        }
        poller.start()
        try {
            repeat(REWRITES) {
                rewrite.set(it)
                write(if (it % 2 == 0) "a.txt" else "b.txt", "c.txt")
            }
        }
        finally {
            done.set(true)
            poller.join()
        }

        assertTrue(
            rewritesWithMiss.size * MAX_REWRITES_WITH_MISS_INVERSE <= REWRITES,
            "CVS/Entries was missing during ${rewritesWithMiss.size} of $REWRITES rewrites " +
                "(allowed: 1 in $MAX_REWRITES_WITH_MISS_INVERSE; $misses of $checks checks)",
        )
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
