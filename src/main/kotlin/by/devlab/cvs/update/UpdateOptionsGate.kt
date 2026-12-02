package by.devlab.cvs.update

import com.intellij.cvsSupport2.CvsVcs2
import com.intellij.cvsSupport2.config.CvsConfiguration
import com.intellij.ide.IdeEventQueue
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.options.Configurable
import com.intellij.openapi.project.Project
import com.intellij.openapi.project.guessProjectDir
import com.intellij.openapi.vcs.AbstractVcs
import com.intellij.openapi.vcs.FilePath
import com.intellij.openapi.vcs.update.ActionInfo
import com.intellij.openapi.vcs.update.UpdateEnvironment
import java.awt.event.InputEvent

/**
 * Opens the IDE's Update options before an update that would apply a date, a branch/tag or a merge (`update -j`) saved
 * in the Update settings (owner's request: the saved date silently took the working copy back in time while the dialog
 * stayed hidden; a saved merge is re-applied the same way). Called from `CvsUpdateEnvironment.validateOptions`, which the IDE runs on the UI thread before every update
 * of CVS roots and before its own options dialog; false stops the update.
 */
@Service(Service.Level.PROJECT)
class UpdateOptionsGate(private val project: Project) {

    /** How the options are asked for; tests replace it. */
    internal var prompt: UpdateOptionsPrompt = PlatformUpdateOptionsPrompt

    /** Whether the update of [roots] may go on; [environment] supplies the CVS options page of the dialog. */
    fun allowsUpdate(roots: Collection<FilePath>, environment: UpdateEnvironment): Boolean {
        val configuration = CvsConfiguration.getInstance(project)
        val saved = configuration.UPDATE_DATE_OR_REVISION_SETTINGS.overridesDefault() ||
            configuration.MERGING_MODE != CvsConfiguration.DO_NOT_MERGE
        if (!saved) return true
        if (prompt.ideShowsOptions(project)) return true
        // Through the environment, as the IDE's own dialog does: it then keeps the dialog's Clean copy / Reset sticky.
        val configurable = environment.createConfigurable(roots) ?: return true
        return prompt.showOptions(project, configurable, scopeName(roots))
    }

    private fun scopeName(roots: Collection<FilePath>): String {
        val root = roots.singleOrNull() ?: return "Project"
        return when {
            !root.isDirectory -> "File"
            root.virtualFile != null && root.virtualFile == project.guessProjectDir() -> "Project"
            else -> "Directory"
        }
    }

    companion object {
        @JvmStatic
        fun getInstance(project: Project): UpdateOptionsGate = project.service()
    }
}

/** The Update options dialog of the IDE, as the gate sees it. */
interface UpdateOptionsPrompt {
    /** Whether the IDE shows its Update options itself for the update being started. */
    fun ideShowsOptions(project: Project): Boolean

    /** Shows the Update options with [configurable]; true on OK (the options are applied), false on Cancel. */
    fun showOptions(project: Project, configurable: Configurable, scopeName: String): Boolean
}

private object PlatformUpdateOptionsPrompt : UpdateOptionsPrompt {

    /** The IDE's own rule: the "show only with Shift" option off, or Shift held on the action's input event. */
    override fun ideShowsOptions(project: Project): Boolean {
        if (ActionInfo.UPDATE.showOptions(project)) return true
        val event = IdeEventQueue.getInstance().trueCurrentEvent as? InputEvent ?: return false
        return event.isShiftDown
    }

    override fun showOptions(project: Project, configurable: Configurable, scopeName: String): Boolean =
        ActionInfo.UPDATE
            .createOptionsDialog(project, linkedMapOf<Configurable, AbstractVcs>(configurable to CvsVcs2.getInstance(project)), scopeName)
            .showAndGet()
}
