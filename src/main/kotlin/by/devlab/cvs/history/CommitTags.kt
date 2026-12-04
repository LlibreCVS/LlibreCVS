package by.devlab.cvs.history

import com.intellij.cvsSupport2.CvsUtil
import com.intellij.cvsSupport2.application.CvsEntriesManager
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.project.Project
import com.intellij.openapi.vcs.FilePath
import com.intellij.openapi.vfs.LocalFileSystem
import java.io.File

/**
 * After a commit with a tag (repository-tags design decision 14): the tag points at the new revision of each committed
 * file, read from the working copy's `CVS/Entries` and `CVS/Repository`, with no server request.
 */
object CommitTags {

    private val LOG = logger<CommitTags>()

    /** [tag] was put on the committed [files] (moved when [move], design decision 17b). */
    @JvmStatic
    fun committed(project: Project, files: Array<FilePath>, tag: String, move: Boolean) {
        if (tag.isBlank()) return
        try {
            val tags = RepositoryTags.getInstance(project)
            for ((dir, inDir) in files.filterNot { it.isDirectory }.groupBy { it.ioFile.parentFile }) {
                if (dir == null) continue
                val root = root(dir) ?: continue
                val repository = CvsUtil.getRepositoryFor(dir) ?: continue
                val revisions = CvsUtil.getEntriesIn(dir)?.entries.orEmpty().filter { !it.isDirectory }
                    .associate { it.fileName to it.revision }
                val heads = inDir.mapNotNull { file ->
                    val revision = revisions[file.name]?.takeIf { it.isNotEmpty() && !it.startsWith("-") } ?: return@mapNotNull null
                    "${repository.trimEnd('/')}/${file.name}" to revision
                }.toMap()
                tags.tagged(root, tag, heads, move)
            }
        } catch (e: Exception) {
            if (e is com.intellij.openapi.progress.ProcessCanceledException) throw e
            LOG.warn("Could not update the shown tags after the commit with tag $tag", e)
        }
    }

    /** The CVS root of the working-copy folder [dir], as the Repository view's changesets name it. */
    private fun root(dir: File): String? {
        val vfs = LocalFileSystem.getInstance().findFileByIoFile(dir) ?: return null
        return CvsEntriesManager.getInstance().getCvsConnectionSettingsFor(vfs)?.cvsRootAsString
    }
}
