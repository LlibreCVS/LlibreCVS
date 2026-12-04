package by.devlab.cvs

import com.intellij.testFramework.junit5.TestApplication
import com.intellij.testFramework.junit5.fixture.projectFixture
import com.intellij.testFramework.junit5.fixture.tempPathFixture
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.RegisterExtension
import java.nio.charset.Charset
import java.nio.file.Files
import java.nio.file.Path

/**
 * Capability cvs-operations, requirement "Update brings in changes committed by others" (design decisions 12, 13):
 * `alice` works in copy A, `bob` ("another user") in copy B; B commits, A updates.
 */
@TestApplication
class UpdateTest {

    companion object {
        @JvmField
        @RegisterExtension
        val session = CvsTestSession()

        val WINDOWS_1251: Charset = Charset.forName("windows-1251")
    }

    private val project = projectFixture(tempPathFixture(), openAfterCreation = true)

    @Test
    @DisplayName("Update brings another user's change; Update brings a newly added file; Update keeps local edits")
    fun updateBringsChangesAndAddedFilesAndKeepsLocalEdits() {
        val (a, b) = twoWorkingCopies("update-change", Charsets.UTF_8)
        TestData.edit(a.resolve("план.txt"), "план\nправка alice, не закоммичена\n".toByteArray())
        TestData.edit(b.resolve("заметки.txt"), "первая строка\nстрока от bob\n".toByteArray())
        val added = b.resolve("Новый файл.txt")
        TestData.write(added, "добавлено bob\n".toByteArray())
        session.add(project.get(), added)
        session.commit(project.get(), listOf(b.resolve("заметки.txt"), added), "bob меняет заметки и добавляет файл")

        session.update(project.get(), a)

        scenario("Update brings another user's change") {
            assertEquals("первая строка\nстрока от bob\n", TestData.text(a.resolve("заметки.txt"), Charsets.UTF_8))
            assertEquals("1.2", session.revision(a.resolve("заметки.txt")))
        }
        scenario("Update brings a newly added file") {
            assertEquals("добавлено bob\n", TestData.text(a.resolve("Новый файл.txt"), Charsets.UTF_8))
        }
        scenario("Update keeps local edits") {
            assertEquals("план\nправка alice, не закоммичена\n", TestData.text(a.resolve("план.txt"), Charsets.UTF_8))
        }
    }

    // Review focus: a directory with a windows-1251 name, added by another user, must arrive.
    @Test
    @DisplayName("Update brings a newly added file (windows-1251, new Cyrillic directory)")
    fun updateBringsANewlyAddedFileInANewWindows1251Directory() {
        val (a, b) = twoWorkingCopies("update-added-cp1251", WINDOWS_1251)
        val directory = b.resolve("Новая папка")
        val added = directory.resolve("Приказ №1.txt")
        TestData.write(added, "текст приказа\n".toByteArray(WINDOWS_1251))
        session.add(project.get(), directory, added)
        session.commit(project.get(), listOf(added), "bob добавляет приказ")

        session.update(project.get(), a)

        assertEquals("текст приказа\n", TestData.text(a.resolve("Новая папка/Приказ №1.txt"), WINDOWS_1251))
        // The round trip alone would hide a plugin that ignored its encoding (see CheckoutTest).
        assertTrue(Files.isRegularFile(session.server.repositoryFile("update-added-cp1251/Новая папка/Приказ №1.txt,v")))
        assertEquals("1.1", session.revision(a.resolve("Новая папка/Приказ №1.txt"), WINDOWS_1251))
    }

    /** Runs [checks] and reports a failure under the scenario [name]. */
    private fun scenario(name: String, checks: () -> Unit) {
        try {
            checks()
        } catch (e: Throwable) {
            throw AssertionError("$name: ${e.message}", e)
        }
    }

    /** Imports a two-file module, checks it out as `alice` (A) and `bob` (B), and maps both copies to CVS. */
    private fun twoWorkingCopies(module: String, charset: Charset): Pair<Path, Path> {
        session.useEncoding(charset)
        val seed = session.newDirectory("$module-seed")
        TestData.write(seed.resolve("заметки.txt"), "первая строка\n".toByteArray(charset))
        TestData.write(seed.resolve("план.txt"), "план\n".toByteArray(charset))
        session.importModule("alice", seed, module, binaryExtensions = listOf("bin"))
        val a = session.checkout("alice", module, session.newDirectory("$module-a"))
        val b = session.checkout("bob", module, session.newDirectory("$module-b"))
        session.mapToCvs(project.get(), a, b)
        return a to b
    }
}
