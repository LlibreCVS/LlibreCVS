package by.devlab.cvs.branches

import com.intellij.openapi.project.Project

/** How [TestPrompts] marks a question asked while the change list was still updating. */
const val STILL_UPDATING = "(change list still updating)"

/** [BranchPrompts] for tests: records every question and answers it as told; [onAsk] runs when a question comes. */
class TestPrompts(
    var confirmSwitch: SwitchChoice = SwitchChoice.SWITCH,
    var newBranch: NewBranchRequest? = null,
    var existing: ExistingBranchChoice = ExistingBranchChoice.CANCEL,
    var confirmRecreate: Boolean = false,
    var partial: PartialBranchChoice = PartialBranchChoice.SWITCH,
    var confirmMerge: Boolean = true,
    var confirmDelete: Boolean = true,
    var confirmDeleteIrreversible: Boolean = true,
) : BranchPrompts {

    /** The questions asked, as text. */
    val asked = mutableListOf<String>()

    var onAsk: () -> Unit = {}

    override fun confirmSwitch(project: Project, verb: String, target: String, changes: Map<String, Int>, incomplete: Boolean): SwitchChoice {
        asked += "${verb.lowercase()} to $target: $changes${if (incomplete) " $STILL_UPDATING" else ""}"
        onAsk()
        return confirmSwitch
    }

    override fun confirmMerge(project: Project, source: String, changes: Map<String, Int>, incomplete: Boolean): Boolean {
        asked += "merge $source: $changes${if (incomplete) " $STILL_UPDATING" else ""}"
        onAsk()
        return confirmMerge
    }

    override fun confirmPartialBranch(
        project: Project,
        branch: String,
        coverage: Map<String, BranchListService.Coverage>,
    ): PartialBranchChoice {
        asked += "partial $branch: ${coverage.mapValues { (_, it) -> "${it.files} of ${it.total}" }}"
        onAsk()
        return partial
    }

    override fun askNewBranch(project: Project, roots: List<String>): NewBranchRequest? {
        asked += "new branch in $roots"
        onAsk()
        return newBranch
    }

    override fun askExistingBranch(project: Project, branch: String, roots: List<String>): ExistingBranchChoice {
        asked += "existing $branch in $roots"
        onAsk()
        return existing
    }

    override fun confirmRecreate(project: Project, branch: String, warning: String): Boolean {
        asked += "recreate $branch: $warning"
        onAsk()
        return confirmRecreate
    }

    override fun confirmDeleteBranch(project: Project, branch: String, summary: DeleteBranchSummary): Boolean {
        asked += "delete $branch: unmerged ${summary.unmerged}, skipped ${summary.skipped}, failed ${summary.failed}, tags ${summary.tags}"
        onAsk()
        return confirmDelete
    }

    override fun confirmDeleteBranchIrreversible(project: Project, branch: String, warning: String): Boolean {
        asked += "delete $branch irreversibly: $warning"
        onAsk()
        return confirmDeleteIrreversible
    }
}
