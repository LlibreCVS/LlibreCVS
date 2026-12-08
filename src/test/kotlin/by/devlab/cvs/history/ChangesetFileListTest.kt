package by.devlab.cvs.history

import by.devlab.cvs.history.ChangesetFileList.WorkingCopy
import com.intellij.cvsSupport2.changeBrowser.CvsChangeList.FileRevision
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import java.nio.file.Path

/**
 * Capability repository-tags, requirement "Copy File List of a changeset": the text Copy File List puts into the
 * clipboard and the path each file is written as.
 */
class ChangesetFileListTest {

    private val base = Path.of("/work/project").toAbsolutePath()
    private val copies = listOf(WorkingCopy(base.resolve("module-a"), "module-a"))
    private val display = { path: String -> ChangesetFileList.displayPath(path, copies, base) }

    private fun file(path: String, revision: String, removal: Boolean = false, time: Long = 0L) =
        FileRevision(path, revision, removal, time)

    private fun selected(vararg files: FileRevision, tags: TagIndex? = null) =
        ChangesetFileList.Selected("repo", files.toList(), tags, display)

    private val changeset = listOf(
        file("module-a/Main.txt", "1.4"),
        file("module-a/src/Login.txt", "1.3"),
        file("module-a/src/App.txt", "1.2"),
    )

    @Test
    @DisplayName("Copy File List writes project paths in tree order")
    fun copyFileListWritesProjectPathsInTreeOrder() {
        val tags = TagIndex.build(changeset.associate { it.path() to listOf("D502026" to it.number()) })

        assertEquals(
            "/module-a/src/App.txt\n/module-a/src/Login.txt\n/module-a/Main.txt",
            ChangesetFileList.text(changeset, tags, "D502026", display),
        )
    }

    @Test
    @DisplayName("Copy File List adds the not-tagged list")
    fun copyFileListAddsTheNotTaggedList() {
        val tags = TagIndex.build(
            mapOf(
                "module-a/src/App.txt" to listOf("D502026" to "1.2"),
                "module-a/src/Login.txt" to listOf("TEST" to "1.3", "D502026" to "1.2"),
                "module-a/Main.txt" to listOf("D492026" to "1.4"),
            )
        )

        assertEquals(
            "/module-a/src/App.txt\n\n" +
                "Not tagged D502026:\n/module-a/src/Login.txt\n/module-a/Main.txt",
            ChangesetFileList.text(changeset, tags, "D502026", display),
        )
    }

    @Test
    @DisplayName("Copy File List leaves out removed files")
    fun copyFileListLeavesOutRemovedFiles() {
        val files = listOf(file("module-a/Old.txt", "1.5", removal = true), file("module-a/Main.txt", "1.4"))

        assertEquals(
            "Not tagged D502026:\n/module-a/Main.txt",
            ChangesetFileList.text(files, TagIndex.build(emptyMap()), "D502026", display),
        )
    }

    @Test
    @DisplayName("Copy File List with no tagged file")
    fun copyFileListWithNoTaggedFile() {
        val tags = TagIndex.build(changeset.associate { it.path() to listOf("D492026" to it.number()) })

        assertEquals(
            "Not tagged D502026:\n/module-a/src/App.txt\n/module-a/src/Login.txt\n/module-a/Main.txt",
            ChangesetFileList.text(changeset, tags, "D502026", display),
        )
    }

    @Test
    @DisplayName("Copy File List writes the repository path outside the project")
    fun copyFileListWritesTheRepositoryPathOutsideTheProject() {
        val elsewhere = Path.of("/elsewhere/module-b").toAbsolutePath()
        val all = copies + WorkingCopy(elsewhere, "module-b")

        assertEquals("/module-c/lib/Util.txt", ChangesetFileList.displayPath("module-c/lib/Util.txt", all, base))
        assertEquals("/module-b/lib/Util.txt", ChangesetFileList.displayPath("module-b/lib/Util.txt", all, base))
        assertEquals("/module-a/lib/Util.txt", ChangesetFileList.displayPath("module-a/lib/Util.txt", all, null))
        // The deepest module wins; a working copy of the repository root covers every path.
        val nested = listOf(WorkingCopy(base.resolve("root"), ""), WorkingCopy(base.resolve("sub"), "module-a/src"))
        assertEquals("/sub/App.txt", ChangesetFileList.displayPath("module-a/src/App.txt", nested, base))
        assertEquals("/root/module-a/Main.txt", ChangesetFileList.displayPath("module-a/Main.txt", nested, base))
    }

    @Test
    @DisplayName("Copy File List with unreadable tags")
    fun copyFileListWithUnreadableTags() {
        val first = "/module-a/src/App.txt\n/module-a/src/Login.txt\n/module-a/Main.txt"
        assertEquals(first, ChangesetFileList.text(changeset, null, "D502026", display))
        val otherModule = TagIndex.EMPTY.replacing("module-b", TagIndex.build(emptyMap()))
        assertEquals(first, ChangesetFileList.text(changeset, otherModule, "D502026", display))
    }

    @Test
    @DisplayName("Copy File List unites several changesets")
    fun copyFileListUnitesSeveralChangesets() {
        val first = selected(file("module-a/Main.txt", "1.2", time = 1_000), file("module-a/src/App.txt", "1.2", time = 1_000))
        val second = selected(file("module-a/Main.txt", "1.3", time = 2_000), file("module-a/src/Login.txt", "1.2", time = 2_000))

        assertEquals(
            "/module-a/src/App.txt\n/module-a/src/Login.txt\n/module-a/Main.txt",
            ChangesetFileList.text(listOf(first, second), "D502026"),
        )
    }

    @Test
    @DisplayName("Copy File List checks the newest selected revision")
    fun copyFileListChecksTheNewestSelectedRevision() {
        for (tagged in listOf("1.2", "1.3")) {
            val tags = TagIndex.build(mapOf("module-a/Main.txt" to listOf("D502026" to tagged)))
            val older = selected(file("module-a/Main.txt", "1.2", time = 1_000), tags = tags)
            val newer = selected(file("module-a/Main.txt", "1.3", time = 2_000), tags = tags)
            val expected = if (tagged == "1.2") "Not tagged D502026:\n/module-a/Main.txt" else "/module-a/Main.txt"
            assertEquals(expected, ChangesetFileList.text(listOf(older, newer), "D502026"), "tag on $tagged")
            assertEquals(expected, ChangesetFileList.text(listOf(newer, older), "D502026"), "tag on $tagged, reversed")
        }
    }

    @Test
    @DisplayName("Copy File List leaves out a file removed by the newest selected commit")
    fun copyFileListLeavesOutAFileRemovedByTheNewestSelectedCommit() {
        val older = selected(file("module-a/Old.txt", "1.2", time = 1_000), file("module-a/Back.txt", "1.2", removal = true, time = 1_000))
        val newer = selected(file("module-a/Old.txt", "1.3", removal = true, time = 2_000), file("module-a/Back.txt", "1.3", time = 2_000))

        assertEquals("/module-a/Back.txt", ChangesetFileList.text(listOf(older, newer), "D502026"))
        assertEquals("/module-a/Back.txt", ChangesetFileList.text(listOf(newer, older), "D502026"))
    }
}
