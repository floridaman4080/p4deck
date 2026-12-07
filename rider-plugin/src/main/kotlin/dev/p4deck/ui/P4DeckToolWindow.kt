package dev.p4deck.ui

import com.intellij.icons.AllIcons
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.DefaultActionGroup
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.project.DumbAwareToggleAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.wm.ToolWindow
import com.intellij.openapi.wm.ToolWindowFactory
import com.intellij.openapi.wm.ToolWindowManager
import com.intellij.ui.content.Content
import com.intellij.ui.content.ContentFactory
import com.intellij.ui.content.ContentManagerEvent
import com.intellij.ui.content.ContentManagerListener
import dev.p4deck.p4.ChangeDetails
import dev.p4deck.query.ChangeFilter
import dev.p4deck.review.ReviewDocument
import dev.p4deck.review.ReviewPanel
import dev.p4deck.review.ReviewStore
import dev.p4deck.settings.P4DeckSettings

const val TOOL_WINDOW_ID = "P4Deck"

/**
 * Tabs: Pending (polled, P4V's Pending), Submitted (P4V's Submitted), Lookup (changelists
 * looked up by number or double-clicked in the other tabs) and Review (a review written with the
 * p4review tool).
 */
class P4DeckToolWindowFactory : ToolWindowFactory, DumbAware {
    override fun createToolWindowContent(project: Project, toolWindow: ToolWindow) {
        val ui = P4DeckUi.getInstance(project)
        val factory = ContentFactory.getInstance()
        val manager = toolWindow.contentManager
        // The header hides tabs that don't fit; drop the "P4Deck" title so all tabs fit
        // in a narrow side window (ToolWindowContentUi.HIDE_ID_LABEL).
        toolWindow.component.putClientProperty("HideIdLabel", "true")

        val pending = PendingPanel(project)
        val submitted = SubmittedPanel(project)
        ui.pending = pending
        ui.submitted = submitted
        ui.pendingContent = factory.createContent(pending, "Pending", false).also {
            it.isCloseable = false
            it.setDisposer(pending)
            manager.addContent(it)
        }
        ui.submittedContent = factory.createContent(submitted, "Submitted", false).also {
            it.isCloseable = false
            it.setDisposer(submitted)
            manager.addContent(it)
        }
        val lookup = LookupPanel(project)
        ui.lookup = lookup
        ui.lookupContent = factory.createContent(lookup, "Lookup", false).also {
            it.isCloseable = false
            it.setDisposer(lookup)
            manager.addContent(it)
        }
        val review = ReviewPanel(project)
        ui.review = review
        ui.reviewContent = factory.createContent(review, "Review", false).also {
            it.isCloseable = false
            it.setDisposer(review)
            manager.addContent(it)
        }
        manager.addContentManagerListener(object : ContentManagerListener {
            override fun selectionChanged(event: ContentManagerEvent) {
                (event.content.component as? SubmittedPanel)?.loadOnce()
            }
        })
        toolWindow.setAdditionalGearActions(gearActions(project))
    }

    private fun gearActions(project: Project): DefaultActionGroup = DefaultActionGroup().apply {
        add(DiffPreviewToggle(project))
        add(DefaultActionGroup("Show on Double-Click", true).apply {
            add(object : DumbAwareToggleAction("Diff") {
                override fun getActionUpdateThread() = ActionUpdateThread.EDT
                override fun isSelected(e: AnActionEvent) = !P4DeckSettings.getInstance().state.doubleClickOpensSource
                override fun setSelected(e: AnActionEvent, state: Boolean) {
                    if (state) P4DeckSettings.getInstance().state.doubleClickOpensSource = false
                }
            })
            add(object : DumbAwareToggleAction("Source") {
                override fun getActionUpdateThread() = ActionUpdateThread.EDT
                override fun isSelected(e: AnActionEvent) = P4DeckSettings.getInstance().state.doubleClickOpensSource
                override fun setSelected(e: AnActionEvent, state: Boolean) {
                    if (state) P4DeckSettings.getInstance().state.doubleClickOpensSource = true
                }
            })
        })
    }
}

/** Toolbar and gear-menu toggle for the embedded right-hand diff preview pane. */
internal class DiffPreviewToggle(private val project: Project) :
    DumbAwareToggleAction("Show Diff Preview", "Show the selected file's diff on the right side of the tool window", AllIcons.Actions.PreviewDetails) {
    override fun getActionUpdateThread() = ActionUpdateThread.EDT
    override fun isSelected(e: AnActionEvent) = P4DeckSettings.getInstance().state.showDiffPreview
    override fun setSelected(e: AnActionEvent, state: Boolean) {
        P4DeckSettings.getInstance().state.showDiffPreview = state
        P4DeckUi.getInstance(project).syncDiffPreview()
    }
}

/** Gives actions access to the tool window panels of a project. */
@Service(Service.Level.PROJECT)
class P4DeckUi(private val project: Project) {
    var pending: PendingPanel? = null
    var submitted: SubmittedPanel? = null
    var pendingContent: Content? = null
    var submittedContent: Content? = null
    var lookup: LookupPanel? = null
    var lookupContent: Content? = null
    var review: ReviewPanel? = null
    var reviewContent: Content? = null

    private fun withToolWindow(body: (ToolWindow) -> Unit) {
        val toolWindow = ToolWindowManager.getInstance(project).getToolWindow(TOOL_WINDOW_ID) ?: return
        toolWindow.activate { body(toolWindow) }
    }

    /** Adds a changelist to the Lookup tab and shows it there. */
    fun showInLookup(details: ChangeDetails) = withToolWindow { toolWindow ->
        lookupContent?.let { toolWindow.contentManager.setSelectedContent(it, true) }
        lookup?.add(details)
    }

    /** Looks up a changelist node: uses its loaded files, or describes it first. */
    fun showInLookup(node: ChangeNode) {
        val details = node.details
        if (details != null) showInLookup(details) else dev.p4deck.actions.GoToChangelistAction.goTo(project, node.change.number)
    }

    /** Shows the Lookup tab with the number field focused. */
    fun focusLookup() = withToolWindow { toolWindow ->
        lookupContent?.let { toolWindow.contentManager.setSelectedContent(it, true) }
        lookup?.focusInput()
    }

    /** Shows a review in the Review tab. */
    fun showReview(document: ReviewDocument) {
        ReviewStore.getInstance(project).show(document)
        withToolWindow { toolWindow -> reviewContent?.let { toolWindow.contentManager.setSelectedContent(it, true) } }
    }

    /** Switches to the Submitted tab with the given filter applied. */
    fun showSubmitted(filter: ChangeFilter) = withToolWindow { toolWindow ->
        submittedContent?.let { toolWindow.contentManager.setSelectedContent(it, true) }
        submitted?.setFilterAndApply(filter)
    }

    /** Updates the embedded diff preview pane visibility across all change tabs. */
    fun syncDiffPreview() {
        pending?.updateDiffPreview()
        submitted?.updateDiffPreview()
        lookup?.updateDiffPreview()
    }

    companion object {
        fun getInstance(project: Project): P4DeckUi = project.service()
    }
}
