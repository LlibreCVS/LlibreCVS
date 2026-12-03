package by.devlab.cvs.checkout

import com.intellij.openapi.ui.ValidationInfo
import com.intellij.openapi.vcs.CheckoutProvider
import com.intellij.openapi.vcs.ui.VcsCloneComponent
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import java.awt.BorderLayout
import javax.swing.JComponent
import javax.swing.JLabel
import javax.swing.JPanel

/**
 * The CVS page of "Get from Version Control" (design decision 3): a short text that Clone opens the CVS checkout
 * wizard, laid out like the IDE's placeholder page. Clone hands the IDE's [CheckoutProvider.Listener] to [start],
 * which opens the wizard and runs the checkout; building the page starts nothing.
 */
class CvsCloneComponent(private val start: (CheckoutProvider.Listener) -> Unit) : VcsCloneComponent {

    private val view: JComponent = JPanel(BorderLayout()).apply {
        border = JBUI.Borders.emptyLeft(UIUtil.PANEL_REGULAR_INSETS.left)
        add(JLabel(TEXT), BorderLayout.NORTH)
    }

    override fun getView(): JComponent = view

    override fun doClone(listener: CheckoutProvider.Listener) = start(listener)

    override fun isOkEnabled(): Boolean = true

    override fun doValidateAll(): List<ValidationInfo> = emptyList()

    override fun getPreferredFocusedComponent(): JComponent? = null

    override fun dispose() {}

    companion object {
        const val TEXT = "Click Clone to open the CVS checkout wizard."
    }
}
