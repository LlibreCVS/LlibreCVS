package by.devlab.cvs.changeset

import by.devlab.cvs.update.ChangesetCutoff
import com.intellij.cvsSupport2.changeBrowser.CvsChangeList
import java.time.Instant

/**
 * The CVS join of one file of a trunk changeset (single-changeset-merge design decision 5): R is the changeset's
 * revision, P is R with its last number decreased by one.
 *
 * | File in the changeset | Merge | Undo |
 * |---|---|---|
 * | changed (R alive, P exists) | `-j P -j R` | `-j R -j P` |
 * | added (R is `1.1` or `1.1.1.1`, alive) | `-j R` | `-j R -j HEAD:<R time - 1 s, UTC>` |
 * | removed (R dead) | `-j P -j R` | `-j R -j P` |
 * | revived after a removal (R alive, P dead) | `-j P -j R` | `-j R -j P` |
 *
 * A revision `n.1` with n > 1 has no derivable P and is skipped.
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

    /** [number] with its last part decreased by one, or null when that part is 1 or the number is malformed. */
    private fun previous(number: String): String? {
        val parts = number.split('.')
        val last = parts.last().toIntOrNull() ?: return null
        if (last <= 1) return null
        return (parts.dropLast(1) + (last - 1).toString()).joinToString(".")
    }
}
