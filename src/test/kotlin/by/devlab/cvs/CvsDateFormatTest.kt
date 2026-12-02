package by.devlab.cvs

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.netbeans.lib.cvsclient.admin.Entry
import java.nio.file.Files
import java.nio.file.Path
import java.util.Calendar
import java.util.TimeZone
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import kotlin.io.path.extension
import kotlin.io.path.readText

/**
 * Capability cvs-operations, requirement "CVS dates do not depend on IDE classes scheduled for removal".
 */
class CvsDateFormatTest {

    @Test
    @DisplayName("No date format scheduled for removal")
    fun noDateFormatScheduledForRemoval() {
        val forbidden = listOf("com.intellij.util.text.SyncDateFormat", "DateFormatUtil.getDateTimeFormat")
        val offenders = listOf(Path.of("src/main"), Path.of("upstream/opencvs")).flatMap { root ->
            assertTrue(Files.isDirectory(root), "missing source root $root")
            Files.walk(root).use { paths ->
                paths.filter { Files.isRegularFile(it) && it.extension in setOf("java", "kt") }
                    .filter { file -> file.readText(Charsets.ISO_8859_1).let { text -> forbidden.any { it in text } } }
                    .map { it.toString() }
                    .toList()
            }
        }
        assertEquals(emptyList<String>(), offenders, "sources referring to ${forbidden.joinToString()}")
    }

    @Test
    @DisplayName("CVS dates read and written as before")
    fun cvsDatesReadAndWrittenAsBefore() {
        val gmt = Calendar.getInstance(TimeZone.getTimeZone("GMT")).apply {
            clear()
            set(2026, Calendar.DECEMBER, 1, 10, 34, 56)
        }.time
        val pool = Executors.newFixedThreadPool(8)
        try {
            val results = (1..8).map {
                pool.submit(Callable {
                    repeat(500) {
                        val text = Entry.formatLastModifiedDate(gmt)
                        assertEquals("Tue Dec 01 10:34:56 2026", text)
                        assertEquals(gmt, Entry.getLastModifiedDateFormatter().parse(text))
                        val sticky = "2026.12.01.10.34.56"
                        assertEquals(sticky, Entry.STICKY_DATE_FORMAT.format(Entry.STICKY_DATE_FORMAT.parse(sticky)))
                    }
                })
            }
            results.forEach { it.get() }
        } finally {
            pool.shutdownNow()
        }
    }
}
