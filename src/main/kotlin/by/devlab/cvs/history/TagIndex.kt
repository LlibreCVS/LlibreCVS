package by.devlab.cvs.history

import com.intellij.cvsSupport2.changeBrowser.CvsChangeList.FileRevision

/**
 * The shown tags of one CVS root: repository path (`module/dir/file.txt`, as a changeset keeps it) → revision →
 * tag names sorted by name (repository-tags design decisions 2-5, 10, 13, 14).
 *
 * An immutable snapshot: the view reads it on the EDT while a background load or a tagging builds the next one, so
 * every change returns a new index and never touches this one.
 *
 * [modules] are the module paths whose tags were read (null: every path, as for an index built at once); a file outside
 * them is never untagged, so that the commits of a module still being read, or whose read failed, never look untagged
 * while another module of the same root is loaded (design decision 12).
 */
class TagIndex private constructor(
    private val tags: Map<String, Map<String, List<String>>>,
    private val modules: Set<String>?,
) {

    /** The shown tags of [path] at exactly [revision], sorted by name; empty when it carries none. */
    fun tagsOf(path: String, revision: String): List<String> = tags[path]?.get(revision).orEmpty()

    /** Whether the file revision carries no shown tag; a removal is never untagged (design decision 13). */
    fun isUntagged(path: String, revision: String, removal: Boolean): Boolean =
        !removal && covers(path) && tagsOf(path, revision).isEmpty()

    /** Whether the tags of [path] were read (its module is loaded). */
    fun covers(path: String): Boolean = modules == null || modules.any { path.startsWith(prefix(it)) }

    /**
     * The text a commit row shows for the commit's [files] (design decisions 2-5): the union of their tags sorted by
     * name, then ` · N untagged` (or `N untagged` without tags) for the files whose revision carries no shown tag.
     */
    fun rowText(files: List<FileRevision>): String {
        val distinct = files.distinctBy { it.path() to it.number() }
        val shown = distinct.flatMap { tagsOf(it.path(), it.number()) }.toSortedSet()
        val untagged = distinct.count { isUntagged(it.path(), it.number(), it.removal()) }
        val count = if (untagged > 0) "$untagged untagged" else ""
        return listOf(shown.joinToString(", "), count).filter { it.isNotEmpty() }.joinToString(" · ")
    }

    /**
     * The index after [tag] was moved to the revisions [heads] (path → revision): gone from every other revision of
     * those paths, on the given one (design decision 14). Other paths keep it where it was.
     */
    fun moved(tag: String, heads: Map<String, String>): TagIndex {
        if (isHiddenName(tag)) return this
        val result = tags.toMutableMap()
        for ((path, head) in heads) {
            val revisions = result[path].orEmpty().mapValues { (_, names) -> names - tag }.toMutableMap()
            revisions[head] = (revisions[head].orEmpty() + tag).sorted()
            result[path] = revisions.filterValues { it.isNotEmpty() }
        }
        return TagIndex(result, modules)
    }

    /**
     * The index after [tag] was put without moving it on the revisions [heads]: only the paths that carry no such
     * tag yet get it, as the server leaves an existing tag where it is (design decision 17b).
     */
    fun added(tag: String, heads: Map<String, String>): TagIndex =
        moved(tag, heads.filterKeys { path -> tags[path].orEmpty().values.none { tag in it } })

    /** This index with the paths of [module] replaced by those of [loaded] (a new load of that module). */
    fun replacing(module: String, loaded: TagIndex): TagIndex {
        val prefix = prefix(module)
        // The repository root as the module covers every path.
        val covered = if (prefix == "/" || modules == null) null else modules + module
        return TagIndex(tags.filterKeys { !it.startsWith(prefix) } + loaded.tags, covered)
    }

    companion object {
        /** No tags and no module read. */
        val EMPTY = TagIndex(emptyMap(), emptySet())

        private fun prefix(module: String): String = module.trim('/').let { if (it == ".") "" else it } + "/"

        /** An index from the symbolic names of each file ([path] → (tag, revision) pairs), hidden tags dropped. */
        fun build(names: Map<String, List<Pair<String, String>>>): TagIndex =
            TagIndex(
                names.mapValues { (_, pairs) ->
                    pairs.filterNot { (tag, revision) -> isHidden(tag, revision) }
                        .groupBy({ it.second }, { it.first })
                        .mapValues { (_, tags) -> tags.distinct().sorted() }
                }.filterValues { it.isNotEmpty() },
                null,
            )

        /**
         * Whether the tag is never shown (design decision 10): a branch tag (a magic branch number with `0` as its
         * next-to-last part, or a vendor branch with an odd number of parts) or a merge-point tag.
         */
        fun isHidden(tag: String, revision: String): Boolean {
            if (isHiddenName(tag)) return true
            val parts = revision.split('.')
            return parts.size % 2 == 1 || (parts.size >= 4 && parts[parts.size - 2] == "0")
        }

        private fun isHiddenName(tag: String) = "_MERGING_" in tag || "_MERGED_" in tag

        /**
         * The repository path (`module/dir/file.txt`) of the RCS file [rcsFile] (e.g.
         * `/repository/module/dir/Attic/file.txt,v`) of [repository], or null when it lies outside it. A removed
         * file lives in the Attic directory next to it, which upstream's `RevisionWrapper` strips too. A server that
         * names the RCS file in another form gets the path from the first occurrence of [module], as upstream's
         * `LogInformationWrapper.wrap` does, so that the paths agree with the changesets'.
         */
        fun repositoryPath(repository: String, rcsFile: String, module: String? = null): String? {
            var name = rcsFile.replace('\\', '/').removeSuffix(",v")
            val slash = name.lastIndexOf('/')
            if (slash >= 0 && name.substring(0, slash).endsWith("/Attic")) {
                name = name.substring(0, slash - "/Attic".length) + name.substring(slash)
            }
            val root = repository.replace('\\', '/').trimEnd('/') + "/"
            if (name.startsWith(root)) return name.removePrefix(root)
            val index = if (module.isNullOrEmpty()) -1 else name.indexOf(module)
            return if (index >= 0) name.substring(index).trimStart('/') else null
        }
    }
}
