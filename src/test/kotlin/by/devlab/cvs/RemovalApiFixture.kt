@file:Suppress("DEPRECATION", "DEPRECATION_ERROR", "unused", "UnstableApiUsage")

package by.devlab.cvs

import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.ActionGroup
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.components.ServiceManager
import com.intellij.openapi.fileChooser.FileChooserDescriptor
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.TextFieldWithBrowseButton
import com.intellij.ide.wizard.AbstractWizard
import com.intellij.ide.wizard.StepAdapter
import com.intellij.ui.DumbAwareActionButton
import com.intellij.ui.PopupHandler
import com.intellij.ui.SimpleListCellRenderer
import com.intellij.ui.ToolbarDecorator
import javax.swing.JComponent
import javax.swing.JLabel
import javax.swing.JList
import kotlinx.coroutines.runBlocking

/**
 * Plants one use of every UI and service-lookup API that `RemovalApiUsageTest` forbids, so that its test "The scan
 * finds every planted use" can prove each entry able to match, and one kotlinx `runBlocking` call for its test "The
 * scan finds a planted runBlocking call". Never instantiated or called: only its class files are
 * read from the test output.
 */
internal object RemovalApiFixture {

    fun toolbarButton(decorator: ToolbarDecorator) {
        decorator.addExtraAction(object : DumbAwareActionButton("planted") {
            override fun actionPerformed(e: AnActionEvent) = Unit
        })
    }

    fun popup(component: JComponent, group: ActionGroup) {
        PopupHandler.installPopupHandler(component, group, "planted", ActionManager.getInstance())
    }

    fun browse(field: TextFieldWithBrowseButton, project: Project, descriptor: FileChooserDescriptor) {
        field.addBrowseFolderListener("title", "description", project, descriptor)
    }

    fun renderer(list: JList<String>) {
        list.cellRenderer = SimpleListCellRenderer.create { label: JLabel, value: String?, _: Int -> label.text = value }
    }

    fun service(): Project? = ServiceManager.getService(Project::class.java)

    fun blocking(): Int = runBlocking { 1 }

    class Wizard(project: Project) : AbstractWizard<StepAdapter>("planted", project) {
        override fun getHelpID(): String? = null
    }
}
