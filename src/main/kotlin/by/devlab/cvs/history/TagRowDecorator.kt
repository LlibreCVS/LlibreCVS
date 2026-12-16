package by.devlab.cvs.history

import com.intellij.cvsSupport2.CvsVcs2
import com.intellij.cvsSupport2.changeBrowser.CvsChangeList
import com.intellij.cvsSupport2.changeBrowser.CvsCommittedChangesProvider
import com.intellij.cvsSupport2.changeBrowser.CvsRepositoryLocation
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.vcs.ProjectLevelVcsManager
import com.intellij.openapi.vcs.RepositoryLocation
import com.intellij.openapi.vcs.changes.committed.CommittedChangeListDecorator
import com.intellij.openapi.vcs.changes.committed.DecoratorManager
import com.intellij.openapi.vcs.changes.committed.VcsCommittedViewAuxiliary
import com.intellij.openapi.vcs.versionBrowser.CommittedChangeList
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import com.intellij.vcsUtil.VcsUtil
import java.awt.Component
import java.awt.Font
import java.awt.FontMetrics
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.RenderingHints
import java.util.concurrent.atomic.AtomicBoolean
import javax.swing.Icon
import javax.swing.JLabel

/**
 * Shows the tags of a CVS commit in its Repository row (repository-tags design decision 7): the platform draws the row
 * itself and offers only a decorator icon, so the icon paints the row text in the tree font and a muted colour.
 */
class TagRowDecorator(private val project: Project) : CommittedChangeListDecorator {

    override fun decorate(changeList: CommittedChangeList): Icon? {
        if (changeList !is CvsChangeList || project.isDisposed) return null
        val text = RepositoryTags.getInstance(project).rowText(changeList)
        return if (text.isEmpty()) null else TextIcon(text)
    }

    /** An icon that paints [text]. */
    class TextIcon(val text: String) : Icon {
        private val font = UIUtil.getTreeFont()
        private val metrics = metrics(font)

        override fun paintIcon(c: Component?, g: Graphics, x: Int, y: Int) {
            val g2 = g.create() as Graphics2D
            try {
                g2.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON)
                g2.font = font
                g2.color = UIUtil.getContextHelpForeground()
                g2.drawString(text, x + GAP, y + metrics.ascent)
            } finally {
                g2.dispose()
            }
        }

        override fun getIconWidth(): Int = metrics.stringWidth(text) + 2 * GAP

        override fun getIconHeight(): Int = metrics.height
    }

    companion object {
        private val GAP get() = JBUI.scale(4)

        /** The metrics of the tree font, kept while the font stays the same: a row is decorated on every repaint. */
        @Volatile
        private var cachedMetrics: FontMetrics? = null

        private fun metrics(font: Font): FontMetrics =
            cachedMetrics?.takeIf { it.font == font } ?: JLabel().getFontMetrics(font).also { cachedMetrics = it }

        /**
         * What the CVS provider gives a Repository panel (design decisions 7, 11, 17a): the row decorator, repainted
         * whenever tags change, and a tag read for the panel's [location] (for every CVS root of the project when it
         * is null); the panel registers its roots so that their history loads read tags, until it is disposed. Copy File
         * List is a popup action of the panel: the platform puts popup actions into the changeset context menu right
         * after the CommittedChangesToolbar group, and not into the toolbar. The File search field is a toolbar action.
         */
        @JvmStatic
        fun install(project: Project, manager: DecoratorManager, location: RepositoryLocation?): VcsCommittedViewAuxiliary {
            val tags = RepositoryTags.getInstance(project)
            val findLocations = { if (location is CvsRepositoryLocation) listOf(location) else projectLocations(project) }
            val locations = findLocations()
            val roots = locations.map { it.environment.cvsRootAsString }
            val decorator = TagRowDecorator(project)
            val listening = Disposer.newDisposable("LibreCVS Repository tags panel")
            val closed = AtomicBoolean()
            Disposer.register(tags, listening)
            tags.addListener(listening) {
                // Not after the panel is gone: a repaint queued before its dispose is dropped.
                ApplicationManager.getApplication().invokeLater({ manager.repaintTree() }, ModalityState.any()) { closed.get() }
            }
            manager.install(decorator)
            roots.forEach(tags::panelOpened)
            locations.filterNot { it.environment.isOffline }.forEach { tags.reload(it.environment, it.moduleName) }
            // Asks for the locations again on each search: a root may be mapped while the panel is open.
            val fileFilter = ChangesetFileFilter(project.basePath, findLocations)
            manager.setFilteringStrategy(fileFilter)
            val popupActions = listOfNotNull(ActionManager.getInstance().getAction("LibreCVS.CopyFileList"))
            return VcsCommittedViewAuxiliary(popupActions, {
                closed.set(true)
                manager.remove(decorator)
                fileFilter.dispose()
                manager.removeFilteringStrategy(ChangesetFileFilter.KEY)
                Disposer.dispose(listening)
                roots.forEach(tags::panelClosed)
            }, listOf(fileFilter.action))
        }

        /** The repository locations of the project's CVS roots. */
        private fun projectLocations(project: Project): List<CvsRepositoryLocation> {
            val vcs = CvsVcs2.getInstance(project)
            val provider = vcs.committedChangesProvider as? CvsCommittedChangesProvider ?: return emptyList()
            return ProjectLevelVcsManager.getInstance(project).getRootsUnderVcs(vcs)
                .mapNotNull { provider.getLocationFor(VcsUtil.getFilePath(it)) }
        }
    }
}
