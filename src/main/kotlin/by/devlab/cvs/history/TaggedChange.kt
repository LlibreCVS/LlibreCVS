package by.devlab.cvs.history

import com.intellij.cvsSupport2.changeBrowser.CvsChangeList
import com.intellij.cvsSupport2.changeBrowser.CvsChangeList.FileRevision
import com.intellij.openapi.extensions.PluginId
import com.intellij.openapi.project.Project
import com.intellij.openapi.vcs.FileStatus
import com.intellij.openapi.vcs.FileStatusFactory
import com.intellij.openapi.vcs.changes.Change
import com.intellij.openapi.vcs.changes.ContentRevision
import com.intellij.ui.JBColor

/**
 * One file of a CVS commit in the changed-files tree (repository-tags design decision 8): the platform appends
 * [getOriginText] after the file name, and colours the file by [getFileStatus]. Both read the loaded tags at call time:
 * the tags of the file's revision, and red when the root's tags are loaded and its revision carries none.
 */
class TaggedChange(
    before: ContentRevision?,
    after: ContentRevision?,
    private val project: Project,
    private val changeset: CvsChangeList,
    private val file: FileRevision,
) : Change(before, after) {

    override fun getOriginText(project: Project): String? {
        val tags = tags().tagsOf(changeset, file)
        return if (tags.isEmpty()) super.getOriginText(project) else tags.joinToString(", ")
    }

    override fun getFileStatus(): FileStatus = if (tags().isUntagged(changeset, file)) UNTAGGED else super.getFileStatus()

    private fun tags(): RepositoryTags = RepositoryTags.getInstance(project)

    companion object {
        /** A file whose revision in its commit carries no shown tag. */
        @JvmField
        val UNTAGGED: FileStatus =
            FileStatusFactory.getInstance()
                .createFileStatus("LIBRECVS_UNTAGGED", { "Untagged" }, JBColor.RED, PluginId.getId("librecvs"))
    }
}
