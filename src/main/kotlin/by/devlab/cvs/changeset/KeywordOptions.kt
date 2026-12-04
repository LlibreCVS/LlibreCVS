package by.devlab.cvs.changeset

import by.devlab.cvs.branches.CvsRunner
import by.devlab.cvs.changeset.ChangesetMerger.Companion.KEYWORDS_COMPRESSED
import com.intellij.cvsSupport2.CvsUtil
import com.intellij.cvsSupport2.actions.update.UpdateSettings
import com.intellij.cvsSupport2.application.CvsEntriesManager
import com.intellij.cvsSupport2.config.CvsConfiguration
import com.intellij.cvsSupport2.cvshandlers.CommandCvsHandler
import com.intellij.cvsSupport2.cvsoperations.dateOrRevision.RevisionOrDate
import com.intellij.openapi.diagnostic.ControlFlowException
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.vcs.update.UpdatedFiles
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VfsUtil
import com.intellij.vcsUtil.VcsUtil
import org.netbeans.lib.cvsclient.admin.Entry
import org.netbeans.lib.cvsclient.command.KeywordSubstitution
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption

/**
 * Keeps a merge's `-kk` (`update -kk -j …`) off the files it did not change (single-changeset-merge decisions 6 and 18,
 * branch-merge-kk-scope): puts their previous `CVS/Entries` keyword options back and fetches again the files the update
 * rewrote with compressed keywords. Used by the changeset merge and the branch merge.
 */
internal object KeywordOptions {

    private const val BINARY = "-kb"

    private val LOG = logger<KeywordOptions>()

    /** Every file entry of the `CVS/Entries` files below [root], read from disk, by absolute normalized path. */
    fun snapshot(root: Path): Map<Path, Entry> {
        val result = HashMap<Path, Entry>()
        try {
            Files.walk(root).use { paths ->
                paths.filter { Files.isRegularFile(it.resolve("CVS").resolve("Entries")) }.forEach { dir ->
                    entriesIn(dir).filter { !it.isDirectory }.forEach { result[normalized(dir.resolve(it.fileName))] = it }
                }
            }
        } catch (e: Exception) {
            if (e is ControlFlowException) throw e
            LOG.warn("Could not read the entries below $root", e)
        }
        return result
    }

    /**
     * Puts each file's keyword option of [options] (`""` for none) back in its `CVS/Entries` line, one write per
     * directory (OpenCVS's batch write, under its lock); a file without an entry now, or with a `-kb` entry, is left
     * alone. Also under a cancelled indicator.
     */
    fun restore(options: Map<Path, String>) {
        ProgressManager.getInstance().executeNonCancelableSection {
            for ((dir, files) in options.entries.groupBy { it.key.parent }) {
                val current = entriesIn(dir).associateBy { it.fileName }
                val replaced = files.mapNotNull { (file, option) ->
                    val after = current[file.fileName.toString()] ?: return@mapNotNull null
                    val now = after.options.orEmpty()
                    if (now == option || now == BINARY) return@mapNotNull null
                    val fields = after.toString().split('/').toMutableList()
                    fields[4] = option
                    Entry.createEntryForLine(fields.joinToString("/"))
                }
                if (replaced.isEmpty()) continue
                try {
                    CvsUtil.saveEntriesInDirectory(dir.toFile(), replaced)
                } catch (e: IOException) {
                    LOG.warn("Could not restore the keyword options in $dir", e)
                    continue
                }
                LocalFileSystem.getInstance().refreshAndFindFileByNioFile(dir)?.let {
                    CvsEntriesManager.getInstance().clearCachedEntriesFor(it)
                }
            }
        }
    }

    /**
     * Moves [files] aside and fetches them again with one plain `update` (single-changeset-merge decision 18), so their
     * keywords expand. A file the fetch did not bring back, or every file when it failed or was cancelled, is moved back,
     * so none is lost. Returns what went wrong per file; empty when all were fetched.
     */
    fun reexpand(project: Project, files: List<Path>): Map<Path, String> {
        val problems = LinkedHashMap<Path, String>()
        val aside = LinkedHashMap<Path, Path>()
        for (file in files) {
            val other = file.resolveSibling(".#${file.fileName}.librecvs-${System.nanoTime()}")
            try {
                // A rename also works for a read-only file, which Windows does not let delete.
                Files.move(file, other)
                aside[file] = other
            } catch (e: IOException) {
                problems[file] = "$KEYWORDS_COMPRESSED: ${e.message ?: e.javaClass.simpleName}"
            }
        }
        if (aside.isEmpty()) return problems
        val folders = aside.keys.map { it.parent }.distinct()
        val fetched = HashSet<Path>()
        try {
            folders.forEach(::refreshFolder)
            val readOnly = CvsConfiguration.getInstance(project).MAKE_NEW_FILES_READONLY
            val settings = FileUpdateSettings(null, null, null, readOnly)
            val targets = aside.keys.map { VcsUtil.getFilePath(it.toFile(), false) }.toTypedArray()
            val error = CvsRunner.run(project, CommandCvsHandler.createUpdateHandler(targets, settings, project, UpdatedFiles.create()))
            for (file in aside.keys) {
                if (error == null && Files.isRegularFile(file)) fetched.add(file)
                else problems[file] = "$KEYWORDS_COMPRESSED: ${error ?: "CVS did not fetch the file"}"
            }
        } finally {
            ProgressManager.getInstance().executeNonCancelableSection {
                for ((file, other) in aside) {
                    try {
                        if (file in fetched) {
                            other.toFile().setWritable(true)
                            Files.deleteIfExists(other)
                        } else {
                            Files.move(other, file, StandardCopyOption.REPLACE_EXISTING)
                        }
                    } catch (e: IOException) {
                        LOG.warn("Could not clean up $other after fetching $file again", e)
                    }
                }
                folders.forEach(::refreshFolder)
            }
        }
        return problems
    }

    /** Makes the IDE see [folder] as it is on disk: OpenCVS tells the server about files from the VFS. */
    private fun refreshFolder(folder: Path) {
        LocalFileSystem.getInstance().refreshAndFindFileByNioFile(folder)?.let { VfsUtil.markDirtyAndRefresh(false, false, true, it) }
    }

    private fun entriesIn(dir: Path): Collection<Entry> = try {
        CvsUtil.getEntriesIn(dir.toFile())?.entries.orEmpty()
    } catch (_: Exception) {
        emptyList()
    }

    private fun normalized(path: Path): Path = path.toAbsolutePath().normalize()
}

/** The settings of a file update: `-j branch1 [-j branch2]` when given, [keywords], sticky tags kept. */
internal class FileUpdateSettings(
    private val branch1: String?,
    private val branch2: String?,
    private val keywords: KeywordSubstitution?,
    private val readOnly: Boolean,
) : UpdateSettings {
    override fun getPruneEmptyDirectories(): Boolean = true
    override fun getBranch1ToMergeWith(): String? = branch1
    override fun getBranch2ToMergeWith(): String? = branch2
    override fun getResetAllSticky(): Boolean = false
    override fun getDontMakeAnyChanges(): Boolean = false
    override fun getCreateDirectories(): Boolean = true
    override fun getCleanCopy(): Boolean = false
    override fun getRevisionOrDate(): RevisionOrDate = RevisionOrDate.EMPTY
    override fun getKeywordSubstitution(): KeywordSubstitution? = keywords
    override fun getMakeNewFilesReadOnly(): Boolean = readOnly
}
