package by.devlab.cvs.changeset

import com.intellij.cvsSupport2.changeBrowser.CvsChangeList
import org.junit.jupiter.api.Assertions.assertAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.function.Executable
import java.time.Instant

/**
 * The join pairs of a changeset's file (single-changeset-merge design decision 5, branch-changeset-merge design
 * decisions 3 and 4), one case per row of its table in both directions. The server
 * scenarios of [ChangesetMergeTest] prove them end to end.
 */
class ChangesetJoinsTest {

    private val time = Instant.parse("2026-12-03T10:15:30Z").toEpochMilli()

    private fun revision(number: String, removal: Boolean = false) = CvsChangeList.FileRevision("mod/a.txt", number, removal, time)

    private data class Case(val label: String, val number: String, val removal: Boolean, val merge: ChangesetJoins.Join, val undo: ChangesetJoins.Join)

    @Test
    @DisplayName("Join pair for every kind of revision")
    fun joinPairsPerFile() {
        val skip = ChangesetJoins.Join.Skip(ChangesetJoins.PREVIOUS_UNKNOWN)
        val cases = listOf(
            Case("changed 1.5", "1.5", false, ChangesetJoins.Join.Args("1.4", "1.5"), ChangesetJoins.Join.Args("1.5", "1.4")),
            Case("changed vendor 1.1.1.3", "1.1.1.3", false, ChangesetJoins.Join.Args("1.1.1.2", "1.1.1.3"), ChangesetJoins.Join.Args("1.1.1.3", "1.1.1.2")),
            Case("added 1.1", "1.1", false, ChangesetJoins.Join.Args("1.1", null), ChangesetJoins.Join.Args("1.1", "HEAD:2026-12-03 10:15:29 UTC")),
            Case("added vendor 1.1.1.1", "1.1.1.1", false, ChangesetJoins.Join.Args("1.1.1.1", null), ChangesetJoins.Join.Args("1.1.1.1", "HEAD:2026-12-03 10:15:29 UTC")),
            Case("removed dead 1.4", "1.4", true, ChangesetJoins.Join.Args("1.3", "1.4"), ChangesetJoins.Join.Args("1.4", "1.3")),
            Case("revived 1.3 after dead 1.2", "1.3", false, ChangesetJoins.Join.Args("1.2", "1.3"), ChangesetJoins.Join.Args("1.3", "1.2")),
            Case("2.1 skipped", "2.1", false, skip, skip),
            Case("branch first 1.2.2.1", "1.2.2.1", false, ChangesetJoins.Join.Args("1.2", "1.2.2.1"), ChangesetJoins.Join.Args("1.2.2.1", "1.2")),
            Case("branch later 1.2.2.3", "1.2.2.3", false, ChangesetJoins.Join.Args("1.2.2.2", "1.2.2.3"), ChangesetJoins.Join.Args("1.2.2.3", "1.2.2.2")),
            Case("added on a branch 1.1.2.1", "1.1.2.1", false, ChangesetJoins.Join.Args("1.1", "1.1.2.1"), ChangesetJoins.Join.Args("1.1.2.1", "1.1")),
            Case("branch from a branch 1.2.2.1.4.1", "1.2.2.1.4.1", false, ChangesetJoins.Join.Args("1.2.2.1", "1.2.2.1.4.1"), ChangesetJoins.Join.Args("1.2.2.1.4.1", "1.2.2.1")),
            Case("other vendor branch 1.1.3.1", "1.1.3.1", false, ChangesetJoins.Join.Args("1.1", "1.1.3.1"), ChangesetJoins.Join.Args("1.1.3.1", "1.1")),
            Case("removed on a branch dead 1.1.1.1.2.1", "1.1.1.1.2.1", true, ChangesetJoins.Join.Args("1.1.1.1", "1.1.1.1.2.1"), ChangesetJoins.Join.Args("1.1.1.1.2.1", "1.1.1.1")),
        )
        assertAll(cases.flatMap { case ->
            listOf(
                Executable { assertEquals(case.merge, ChangesetJoins.of(revision(case.number, case.removal), ChangesetJoins.Direction.MERGE), "${case.label}, merge") },
                Executable { assertEquals(case.undo, ChangesetJoins.of(revision(case.number, case.removal), ChangesetJoins.Direction.UNDO), "${case.label}, undo") },
            )
        })
    }
}
