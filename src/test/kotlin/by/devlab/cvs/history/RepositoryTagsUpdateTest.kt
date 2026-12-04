package by.devlab.cvs.history

import by.devlab.cvs.CvsTestSession
import by.devlab.cvs.TestData
import by.devlab.cvs.tagging.ChangesetTagger
import by.devlab.cvs.tagging.WeekTag
import com.intellij.cvsSupport2.changeBrowser.CvsChangeList
import com.intellij.cvsSupport2.config.CvsConfiguration
import com.intellij.testFramework.junit5.TestApplication
import com.intellij.testFramework.junit5.fixture.projectFixture
import com.intellij.testFramework.junit5.fixture.tempPathFixture
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.RegisterExtension
import java.nio.file.Path
import java.util.concurrent.TimeUnit

/**
 * Capability repository-tags, requirement "Tagging updates the shown tags at once" (design decisions 14, 17b, 17c): no
 * Repository panel is registered, so loading changesets reads no tags; the only read is an explicit [RepositoryTags.reload],
 * and the read counter proves that tagging corrects the shown tags without another one.
 */
@TestApplication
class RepositoryTagsUpdateTest {

    companion object {
        @JvmField
        @RegisterExtension
        val session = CvsTestSession()
    }

    private val project = projectFixture(tempPathFixture(), openAfterCreation = true)

    private val tags: RepositoryTags get() = RepositoryTags.getInstance(project.get())

    @Test
    @DisplayName("Put on Tag adds the tag to the row")
    fun putOnTagAddsTheTagToTheRow() {
        val copy = module("update-put")
        edit(copy, "edit of a")
        load(copy)

        ChangesetTagger(project.get()).tag(changeset(copy, "edit of a"), "TEST", move = true)

        assertEquals("TEST", tags.rowText(changeset(copy, "edit of a")))
        assertEquals(1, tags.loadCount)
    }

    @Test
    @DisplayName("Moved week tag leaves the older commit")
    fun movedWeekTagLeavesTheOlderCommit() {
        val copy = module("update-week")
        edit(copy, "first week edit", weekTag = true)
        load(copy)

        edit(copy, "second week edit", weekTag = true)

        val older = changeset(copy, "first week edit")
        assertEquals("1 untagged", tags.rowText(older))
        assertEquals(TaggedChange.UNTAGGED, older.changes.single().fileStatus)
        assertEquals(WeekTag.current(), tags.rowText(changeset(copy, "second week edit")))
        assertEquals(1, tags.loadCount)
    }

    @Test
    @DisplayName("Tag not moved stays where it was")
    fun tagNotMovedStaysWhereItWas() {
        val copy = module("update-keep")
        TestData.edit(copy.resolve("a.txt"), "tagged edit\n".toByteArray())
        session.commitWithTag(project.get(), listOf(copy.resolve("a.txt")), "tagged edit", "TEST")
        edit(copy, "later edit")
        load(copy)

        ChangesetTagger(project.get()).tag(changeset(copy, "later edit"), "TEST", move = false)

        assertEquals("TEST", tags.rowText(changeset(copy, "tagged edit")))
        assertEquals("1 untagged", tags.rowText(changeset(copy, "later edit")))
        assertEquals(1, tags.loadCount)
    }

    /** A module with `a.txt`, checked out and mapped to CVS. */
    private fun module(name: String): Path {
        val seed = session.newDirectory("$name-seed")
        TestData.write(seed.resolve("a.txt"), "a\n".toByteArray())
        session.importModule("alice", seed, name)
        val copy = session.checkout("alice", name, session.newDirectory(name))
        session.mapToCvs(project.get(), copy)
        return copy
    }

    /** Edits and commits `a.txt` with [message], with the current week's tag if [weekTag]. */
    private fun edit(copy: Path, message: String, weekTag: Boolean = false) {
        TestData.edit(copy.resolve("a.txt"), "$message\n".toByteArray())
        val configuration = CvsConfiguration.getInstance(project.get())
        val previous = configuration.TAG_WITH_CURRENT_WEEK
        configuration.TAG_WITH_CURRENT_WEEK = weekTag
        try {
            session.commit(project.get(), listOf(copy.resolve("a.txt")), message)
        } finally {
            configuration.TAG_WITH_CURRENT_WEEK = previous
        }
    }

    /** The one explicit tag read of the working copy's module. */
    private fun load(copy: Path) {
        val location = session.repositoryLocation(project.get(), copy)
        tags.reload(location.environment, location.moduleName).get(120, TimeUnit.SECONDS)
    }

    private fun changeset(copy: Path, message: String): CvsChangeList {
        val changesets = session.changesets(project.get(), copy)
        return changesets.singleOrNull { it.comment.trim() == message }
            ?: throw AssertionError("no single changeset '$message' in ${changesets.map { it.comment.trim() }}")
    }
}
