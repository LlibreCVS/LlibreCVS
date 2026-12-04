package by.devlab.cvs.history

import com.intellij.cvsSupport2.changeBrowser.CvsChangeList.FileRevision
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.MethodSource

/**
 * Capability repository-tags (design decisions 2-5, 10, 13, 14): the pure tag index built from the symbolic names
 * `rlog -h` reports per file, the row text of a commit, and the in-place move after tagging.
 */
class TagIndexTest {

    /** One row of the table: the scenario, the symbolic names per file, the commit's files and the row text. */
    class Row(
        val name: String,
        val names: Map<String, List<Pair<String, String>>>,
        val commit: List<FileRevision>,
        val text: String,
    ) {
        override fun toString() = name
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("rows")
    @DisplayName("Row text")
    fun rowText(row: Row) {
        assertEquals(row.text, TagIndex.build(row.names).rowText(row.commit))
    }

    @ParameterizedTest(name = "RCS file name to repository path: {0}")
    @MethodSource("rcsFiles")
    fun rcsFileNameToRepositoryPath(rcsFile: String, path: String?) {
        assertEquals(path, TagIndex.repositoryPath("/c/repo", rcsFile))
    }

    @Test
    @DisplayName("Tags of one file revision and whether it is untagged")
    fun tagsOfOneFileRevision() {
        val index = TagIndex.build(mapOf("m/a.txt" to listOf("TEST" to "1.2", "D482026" to "1.2"), "m/b.txt" to emptyList()))

        assertEquals(listOf("D482026", "TEST"), index.tagsOf("m/a.txt", "1.2"))
        assertFalse(index.isUntagged("m/a.txt", "1.2", removal = false))
        assertTrue(index.isUntagged("m/b.txt", "1.3", removal = false))
        assertFalse(index.isUntagged("m/gone.txt", "1.3", removal = true))
    }

    @Test
    @DisplayName("move")
    fun move() {
        val index = TagIndex.build(mapOf("m/a.txt" to listOf("TEST" to "1.2", "PROD" to "1.2"), "m/b.txt" to listOf("TEST" to "1.1")))

        val moved = index.moved("TEST", mapOf("m/a.txt" to "1.3"))

        assertEquals(listOf("PROD"), moved.tagsOf("m/a.txt", "1.2"))
        assertEquals(listOf("TEST"), moved.tagsOf("m/a.txt", "1.3"))
        assertEquals(listOf("TEST"), moved.tagsOf("m/b.txt", "1.1"))
        // The original snapshot is never changed: the EDT may be reading it.
        assertEquals(listOf("PROD", "TEST"), index.tagsOf("m/a.txt", "1.2"))
    }

    @Test
    @DisplayName("no move")
    fun noMove() {
        val index = TagIndex.build(mapOf("m/a.txt" to listOf("TEST" to "1.2"), "m/b.txt" to emptyList()))

        val added = index.added("TEST", mapOf("m/a.txt" to "1.3", "m/b.txt" to "1.4"))

        assertEquals(listOf("TEST"), added.tagsOf("m/a.txt", "1.2"))
        assertEquals(emptyList<String>(), added.tagsOf("m/a.txt", "1.3"))
        assertEquals(listOf("TEST"), added.tagsOf("m/b.txt", "1.4"))
    }

    @Test
    @DisplayName("A new load of a module replaces only that module's paths")
    fun newLoadReplacesTheModule() {
        val index = TagIndex.build(mapOf("m/a.txt" to listOf("OLD" to "1.1"), "other/c.txt" to listOf("KEEP" to "1.1")))

        val replaced = index.replacing("m", TagIndex.build(mapOf("m/b.txt" to listOf("NEW" to "1.1"))))

        assertEquals(emptyList<String>(), replaced.tagsOf("m/a.txt", "1.1"))
        assertEquals(listOf("NEW"), replaced.tagsOf("m/b.txt", "1.1"))
        assertEquals(listOf("KEEP"), replaced.tagsOf("other/c.txt", "1.1"))
    }

    @Test
    @DisplayName("A module whose tags were not read is not untagged while another module of the root is loaded")
    fun moduleNotReadIsNotUntagged() {
        val index = TagIndex.EMPTY.replacing("m", TagIndex.build(mapOf("m/a.txt" to emptyList())))

        assertEquals("", index.rowText(listOf(file("other/x.txt", "1.2"))))
        assertFalse(index.isUntagged("other/x.txt", "1.2", removal = false))
        assertEquals("1 untagged", index.rowText(listOf(file("m/a.txt", "1.2"))))
    }

    @Test
    @DisplayName("An unknown RCS file has no repository path")
    fun unknownRcsFile() {
        assertNull(TagIndex.repositoryPath("/c/repo", "/elsewhere/m/a.txt,v"))
    }

    @Test
    @DisplayName("RCS file name in another form is found by its module")
    fun rcsFileInAnotherForm() {
        assertEquals("m/dir/gone.txt", TagIndex.repositoryPath("/c/repo", "C:/cvs/repo/m/dir/Attic/gone.txt,v", "m"))
    }

    companion object {
        private fun file(path: String, revision: String, removal: Boolean = false) = FileRevision(path, revision, removal, 0)

        @JvmStatic
        fun rows(): List<Arguments> = listOf(
            Row(
                "Row shows tags at the commit's revisions",
                mapOf("m/a.txt" to listOf("TEST" to "1.2"), "m/b.txt" to listOf("D482026" to "1.3")),
                listOf(file("m/a.txt", "1.2"), file("m/b.txt", "1.3")),
                "D482026, TEST",
            ),
            Row(
                "Row shows every tag of a revision",
                mapOf("m/a.txt" to listOf("PROD" to "1.2", "TEST" to "1.2", "D472026" to "1.2")),
                listOf(file("m/a.txt", "1.2")),
                "D472026, PROD, TEST",
            ),
            Row(
                "Tag on a later revision is not shown",
                mapOf("m/a.txt" to listOf("TEST" to "1.3")),
                listOf(file("m/a.txt", "1.2")),
                "1 untagged",
            ),
            Row(
                "Some files untagged",
                mapOf("m/a.txt" to listOf("TEST" to "1.2"), "m/b.txt" to emptyList(), "m/c.txt" to emptyList()),
                listOf(file("m/a.txt", "1.2"), file("m/b.txt", "1.3"), file("m/c.txt", "1.4")),
                "TEST · 2 untagged",
            ),
            Row(
                "No file tagged",
                mapOf("m/a.txt" to emptyList(), "m/b.txt" to emptyList()),
                listOf(file("m/a.txt", "1.2"), file("m/b.txt", "1.3")),
                "2 untagged",
            ),
            Row(
                "Removed file is not counted",
                mapOf("m/gone.txt" to emptyList(), "m/a.txt" to listOf("TEST" to "1.2")),
                listOf(file("m/gone.txt", "1.2", removal = true), file("m/a.txt", "1.2")),
                "TEST",
            ),
            Row(
                "Merge-point tag is hidden",
                mapOf("m/a.txt" to listOf("BR_MERGED_HEAD" to "1.2", "HEAD_MERGING_BR" to "1.2")),
                listOf(file("m/a.txt", "1.2")),
                "1 untagged",
            ),
            Row(
                "Branch tag is hidden",
                mapOf("m/a.txt" to listOf("BR" to "1.2.0.2", "vendor" to "1.1.1", "TEST" to "1.2")),
                listOf(file("m/a.txt", "1.2")),
                "TEST",
            ),
            Row(
                "vendor revision tag",
                mapOf("m/a.txt" to listOf("START" to "1.1.1.1", "vendor" to "1.1.1")),
                listOf(file("m/a.txt", "1.1.1.1")),
                "START",
            ),
            Row(
                "branch revision tag",
                mapOf("m/a.txt" to listOf("FIX1" to "1.2.2.1", "BR" to "1.2.0.2")),
                listOf(file("m/a.txt", "1.2.2.1")),
                "FIX1",
            ),
            Row(
                "nothing tagged and nothing untagged",
                mapOf("m/gone.txt" to emptyList()),
                listOf(file("m/gone.txt", "1.2", removal = true)),
                "",
            ),
        ).map { Arguments.of(it) }

        @JvmStatic
        fun rcsFiles(): List<Arguments> = listOf(
            Arguments.of("/c/repo/m/a.txt,v", "m/a.txt"),
            Arguments.of("/c/repo/m/dir/b.txt,v", "m/dir/b.txt"),
            Arguments.of("/c/repo/m/dir/Attic/gone.txt,v", "m/dir/gone.txt"),
        )
    }
}
