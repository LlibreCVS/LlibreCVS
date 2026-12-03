package by.devlab.cvs.changeset

import by.devlab.cvs.update.ChangesetCutoff
import com.intellij.cvsSupport2.changeBrowser.CvsChangeList
import java.time.Instant

/**
 * The CVS join of one file of a changeset (single-changeset-merge design decision 5, branch-changeset-merge design
 * decisions 3 and 4): R is the changeset's revision, P the revision before it.
 *
 * | File in the changeset | P | Merge | Undo |
 * |---|---|---|---|
 * | changed on the trunk or a vendor branch (R alive, P exists) | R with its last number less one | `-j P -j R` | `-j R -j P` |
 * | added on the trunk (R is `1.1` or `1.1.1.1`, alive) | none | `-j R` | `-j R -j HEAD:<R time - 1 s, UTC>` |
 * | removed (R dead) | as for a change | `-j P -j R` | `-j R -j P` |
 * | revived after a removal (R alive, P dead) | as for a change | `-j P -j R` | `-j R -j P` |
 * | changed on a branch, `x.y.b.n` with n > 1 | `x.y.b.(n-1)` | `-j P -j R` | `-j R -j P` |
 * | first on a branch, `x.y.b.1` (changed, removed, or added on the branch with a dead `x.y`) | the branch point `x.y` | `-j P -j R` | `-j R -j P` |
 *
 * A trunk revision `n.1` with n > 1 has no derivable P and is skipped.
 */
object ChangesetJoins {

    /** The skip reason of a file whose previous revision cannot be derived. */
    const val PREVIOUS_UNKNOWN = "its previous revision is unknown"

    /** Whether the changeset's changes are brought into the working copy or taken out of it. */
    enum class Direction { MERGE, UNDO }

    /** What to do with one file: join with `-j first [-j second]`, or skip it for [Skip.reason]. */
    sealed interface Join {
        data class Args(val first: String, val second: String?) : Join

        data class Skip(val reason: String) : Join
    }

    /** The join of [revision] in [direction]. */
    fun of(revision: CvsChangeList.FileRevision, direction: Direction): Join {
        val r = revision.number()
        if (!revision.removal() && isFirst(r)) {
            return when (direction) {
                Direction.MERGE -> Join.Args(r, null)
                // Before the file existed: the trunk as of one second before its first revision (CVS dates have whole
                // seconds), which joins as the file's removal.
                Direction.UNDO -> Join.Args(r, "HEAD:" + ChangesetCutoff(Instant.ofEpochMilli(revision.time() - 1_000)).utcText)
            }
        }
        val p = previous(r) ?: return Join.Skip(PREVIOUS_UNKNOWN)
        return when (direction) {
            Direction.MERGE -> Join.Args(p, r)
            Direction.UNDO -> Join.Args(r, p)
        }
    }

    /** Whether [number] is a file's first revision: `1.1`, or the first vendor import `1.1.1.1`. */
    private fun isFirst(number: String): Boolean = number == "1.1" || number == "1.1.1.1"

    /**
     * The revision before [number]: its last part decreased by one, or for the first revision on a branch (`x.y.b.1`,
     * not a vendor revision `1.1.1.n`) the branch point `x.y`; null for a trunk `n.1` or when the last part is not a
     * number.
     */
    private fun previous(number: String): String? {
        val parts = number.split('.')
        val last = parts.last().toIntOrNull() ?: return null
        if (last > 1) return (parts.dropLast(1) + (last - 1).toString()).joinToString(".")
        val onBranch = parts.size > 2 && parts.size % 2 == 0 && !isVendor(parts)
        return if (onBranch) parts.dropLast(2).joinToString(".") else null
    }

    /** Whether [parts] number a revision on the vendor branch `1.1.1`. */
    private fun isVendor(parts: List<String>): Boolean = parts.size == 4 && parts.take(3) == listOf("1", "1", "1")
}
