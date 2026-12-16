package by.devlab.cvs.history

import com.intellij.cvsSupport2.changeBrowser.CvsChangeList
import com.intellij.cvsSupport2.changeBrowser.CvsRepositoryLocation
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.Presentation
import com.intellij.openapi.actionSystem.ex.CustomComponentAction
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.vcs.changes.committed.ChangeListFilteringStrategy
import com.intellij.openapi.vcs.changes.committed.CommittedChangesFilterKey
import com.intellij.openapi.vcs.changes.committed.CommittedChangesFilterPriority
import com.intellij.openapi.vcs.versionBrowser.CommittedChangeList
import com.intellij.ui.DocumentAdapter
import com.intellij.ui.SearchTextField
import com.intellij.ui.components.JBLabel
import com.intellij.util.ui.JBUI
import java.awt.BorderLayout
import java.awt.Component
import java.awt.Container
import java.awt.Dimension
import java.nio.file.InvalidPathException
import java.nio.file.Path
import javax.swing.JComponent
import javax.swing.JPanel
import javax.swing.Timer
import javax.swing.event.ChangeEvent
import javax.swing.event.ChangeListener
import javax.swing.event.DocumentEvent
import javax.swing.text.PlainDocument

/**
 * The File search field of a Repository panel (repository-tags, requirement "File search field of the Repository
 * view"): leaves the changesets with a file whose repository path, or whose path from [projectFolder] in one of the
 * working copies at [locations], contains the typed text. Used on the EDT only, as the platform filters there.
 */
class ChangesetFileFilter(
    private val projectFolder: String?,
    private val locations: () -> List<CvsRepositoryLocation>,
) : ChangeListFilteringStrategy {

    private val listeners = mutableListOf<ChangeListener>()
    /** The typed text, shared by the fields of every place that shows the action. */
    private val document = PlainDocument()
    private val delay = Timer(DELAY_MS) { apply() }.apply { isRepeats = false }
    private var text = ""

    /** The toolbar action that shows the field. */
    val action: AnAction = FieldAction()

    init {
        document.addDocumentListener(object : DocumentAdapter() {
            override fun textChanged(e: DocumentEvent) = delay.restart()
        })
    }

    /**
     * A new field on each call: a toolbar too narrow for the field shows the action once more in its overflow popup,
     * and one component cannot be in both.
     */
    private fun createField(): JComponent {
        val field = SearchTextField(false)
        field.textEditor.document = document
        field.textEditor.columns = 10
        field.textEditor.toolTipText = "Show only changesets with a file whose name or path contains this text"
        field.textEditor.addActionListener { apply() }
        return FieldPanel(field)
    }

    /** Drops a text typed just before the panel was closed. */
    fun dispose() = delay.stop()

    private fun apply() {
        delay.stop()
        val typed = document.getText(0, document.length).trim().replace('\\', '/')
        if (typed == text) return
        text = typed
        listeners.toList().forEach { it.stateChanged(ChangeEvent(this)) }
    }

    override fun filterChangeLists(changeLists: List<CommittedChangeList>): List<CommittedChangeList> {
        if (text.isEmpty()) return changeLists
        val copies = workingCopies()
        return changeLists.filter { it is CvsChangeList && matches(it, copies) }
    }

    private fun matches(changeset: CvsChangeList, copies: List<WorkingCopy>): Boolean {
        val repository = changeset.environment.cvsRootAsString
        val ownCopies = copies.filter { it.repository == repository }
        return changeset.fileRevisions.any { file ->
            val path = "/" + file.path()
            path.contains(text, ignoreCase = true) || ownCopies.any { copy ->
                path.startsWith(copy.module) && (copy.folder + path.substring(copy.module.length)).contains(text, ignoreCase = true)
            }
        }
    }

    /** A working copy below the project's folder: its repository, and its module and folder as `/path/`. */
    private class WorkingCopy(val repository: String, val module: String, val folder: String)

    private fun workingCopies(): List<WorkingCopy> {
        val home = projectFolder?.let(::path) ?: return emptyList()
        return locations().mapNotNull { location ->
            val root = location.rootFile?.let { path(it.path) }?.takeIf { it.startsWith(home) } ?: return@mapNotNull null
            WorkingCopy(
                location.environment.cvsRootAsString,
                slashed(location.moduleName),
                slashed(home.relativize(root).joinToString("/")),
            )
        }
    }

    private fun path(text: String): Path? = try {
        Path.of(text).toAbsolutePath().normalize()
    } catch (_: InvalidPathException) {
        null
    }

    /** [path] with one `/` at each end; `/` for the empty path and for `.`, the repository root's module name. */
    private fun slashed(path: String): String =
        path.trim('/').let { if (it.isEmpty() || it == ".") "/" else "/$it/" }

    override fun getKey(): CommittedChangesFilterKey = KEY

    /** The field is on the toolbar, not beside the list. */
    override fun getFilterUI(): JComponent? = null

    override fun addChangeListener(listener: ChangeListener) {
        listeners += listener
    }

    override fun removeChangeListener(listener: ChangeListener) {
        listeners -= listener
    }

    // The filter keeps nothing about the loaded changesets.
    override fun setFilterBase(changeLists: List<CommittedChangeList>) = Unit

    override fun resetFilterBase() = Unit

    override fun appendFilterBase(changeLists: List<CommittedChangeList>) = Unit

    override fun toString(): String = "File"

    /**
     * The label and [field], which is three times as wide as its columns ask for, or narrower, down to that width, when
     * the toolbar's row has less room. The toolbar asks for the preferred width on every layout.
     */
    private class FieldPanel(private val field: SearchTextField) : JPanel(BorderLayout(JBUI.scale(4), 0)) {
        init {
            isOpaque = false
            border = JBUI.Borders.emptyLeft(4)
            add(JBLabel("File:").apply { labelFor = field.textEditor }, BorderLayout.WEST)
            add(field, BorderLayout.CENTER)
        }

        override fun getPreferredSize(): Dimension {
            val least = super.getPreferredSize()
            val full = least.width + 2 * field.preferredSize.width
            return Dimension(roomInRow()?.coerceIn(least.width, full) ?: full, least.height)
        }

        /** The width that the rest of the toolbar and its neighbours leave in their row; null before the row is laid out. */
        private fun roomInRow(): Int? {
            val toolbar = parent ?: return null
            val row = toolbar.parent?.takeIf { it.width > 0 } ?: return null
            return row.width - widthWithout(row, toolbar) - widthWithout(toolbar, this)
        }

        /** The width that [container] needs for its borders and all its visible components but [excluded]. */
        private fun widthWithout(container: Container, excluded: Component): Int =
            container.insets.let { it.left + it.right } +
                container.components.filter { it !== excluded && it.isVisible }.sumOf { it.preferredSize.width }
    }

    private inner class FieldAction : DumbAwareAction(), CustomComponentAction {
        override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.BGT

        override fun actionPerformed(e: AnActionEvent) = Unit

        override fun createCustomComponent(presentation: Presentation, place: String): JComponent = createField()
    }

    companion object {
        private const val DELAY_MS = 300

        /**
         * The platform keeps one filter per priority (the key compares nothing else): TEXT is its own search field,
         * STRUCTURE and USER its Filter by menu, NONE that menu's empty choice. It uses MERGE for nothing.
         */
        val KEY = CommittedChangesFilterKey("LibreCVS.File", CommittedChangesFilterPriority.MERGE)
    }
}
