package dev.p4deck.ui

import com.intellij.icons.AllIcons
import com.intellij.ide.util.PropertiesComponent
import com.intellij.openapi.Disposable
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.DefaultActionGroup
import com.intellij.openapi.actionSystem.ex.ComboBoxAction
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.DumbAwareToggleAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.SimpleToolWindowPanel
import com.intellij.openapi.util.Disposer
import com.intellij.ui.OnePixelSplitter
import com.intellij.ui.ScrollPaneFactory
import com.intellij.ui.components.JBLabel
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import com.intellij.util.ui.tree.TreeUtil
import dev.p4deck.p4.ChangeDetails
import dev.p4deck.p4.ChangeKind
import dev.p4deck.p4.P4Service
import dev.p4deck.p4.PendingListener
import dev.p4deck.p4.PendingScope
import dev.p4deck.p4.PendingSnapshot
import dev.p4deck.p4.QueryResult
import dev.p4deck.p4.SubmittedScope
import dev.p4deck.p4.WorkspaceListener
import dev.p4deck.query.ChangeFilter
import dev.p4deck.settings.P4DeckSettings
import java.awt.BorderLayout
import java.text.SimpleDateFormat
import java.util.Date
import javax.swing.JComponent
import javax.swing.JPanel

/**
 * Base for the Pending and Submitted tabs: toolbar, an optional condition filter bar, the change
 * tree and a status line.
 */
abstract class ChangesPanel(protected val project: Project, private val key: String) : SimpleToolWindowPanel(true, true), Disposable {
    val tree = ChangeTree(project)
    private val status = JBLabel().apply {
        foreground = UIUtil.getContextHelpForeground()
        border = JBUI.Borders.empty(2, 6)
    }
    private val props get() = PropertiesComponent.getInstance(project)

    var filter: ChangeFilter = FilterBar.fromJson(props.getValue("p4deck.filter.$key"))
        private set
    private val filterBar = FilterBar(filter) { applyFilter(it) }.apply { isVisible = !filter.isEmpty }
    private val diffPreview = DiffPreviewPanel(project, tree)
    private val previewSplitter = OnePixelSplitter(false, "p4deck.diffPreview.proportion.$key", 0.35f)

    protected fun init(extraActions: List<AnAction>) {
        Disposer.register(this, diffPreview)
        val group = DefaultActionGroup().apply {
            add(DumbAwareAction.create("Refresh", AllIcons.Actions.Refresh) { refresh() })
            add(SearchToggle())
            add(ActionManager.getInstance().getAction("P4Deck.GoToChangelist"))
            addSeparator()
            extraActions.forEach(::add)
            addSeparator()
            add(DiffPreviewToggle(project))
            add(DumbAwareAction.create("Expand All", AllIcons.Actions.Expandall) { tree.expandAll() })
            add(DumbAwareAction.create("Collapse All", AllIcons.Actions.Collapseall) { TreeUtil.collapseAll(tree.component, 0) })
        }
        val toolbar = ActionManager.getInstance().createActionToolbar("P4DeckToolbar", group, true)
        toolbar.targetComponent = tree.component
        setToolbar(toolbar.component)
        tree.installPopup(ChangeActions(project, tree).group())
        tree.onChangeDoubleClick = { P4DeckUi.getInstance(project).showInLookup(it) }
        val body = JPanel(BorderLayout()).apply {
            add(filterBar, BorderLayout.NORTH)
            add(ScrollPaneFactory.createScrollPane(tree.component, true), BorderLayout.CENTER)
            add(status, BorderLayout.SOUTH)
        }
        previewSplitter.firstComponent = body
        updateDiffPreview()
        setContent(previewSplitter)
        project.messageBus.connect(this).subscribe(WorkspaceListener.TOPIC, WorkspaceListener {
            ApplicationManager.getApplication().invokeLater({ onWorkspaceChanged() }, project.disposed)
        })
    }

    fun updateDiffPreview() {
        val show = P4DeckSettings.getInstance().state.showDiffPreview
        previewSplitter.secondComponent = if (show) diffPreview.component else null
        diffPreview.active = show
    }

    fun setFilterAndApply(newFilter: ChangeFilter) {
        filterBar.setFilter(newFilter)
        filterBar.isVisible = true
        applyFilter(newFilter)
    }

    private fun applyFilter(newFilter: ChangeFilter) {
        filter = newFilter
        props.setValue("p4deck.filter.$key", FilterBar.toJson(newFilter))
        refresh()
    }

    protected fun setStatus(text: String) {
        status.text = text
    }

    protected fun filterText(): String = if (filter.isEmpty) "" else " · filter: ${filter.summary()}"

    protected fun now(): String = SimpleDateFormat("HH:mm:ss").format(Date())

    protected fun limitText(result: QueryResult): String =
        if (result.limited) " · newest ${limit()} only, narrow the filter or scope" else ""

    protected fun limit(): Int = P4DeckSettings.getInstance().state.historyLimit

    /** Runs a query in the background and shows the result. */
    protected fun load(what: String, query: () -> QueryResult) {
        setStatus("Loading $what…")
        ApplicationManager.getApplication().executeOnPooledThread {
            val result = runCatching(query)
            ApplicationManager.getApplication().invokeLater({
                result.onSuccess { r ->
                    // Changes of this workspace: take the open files from the live snapshot, so
                    // their icons show whether they have files.
                    val live = P4Service.getInstance(project).pending
                    val local = live.changes.mapTo(HashSet()) { it.number }
                    tree.setChanges(arrange(r.changes.map {
                        ChangeNode(it, if (it.status == "pending" && it.number in local)
                            ChangeDetails(it, ChangeKind.PENDING_LOCAL, live.files[it.number].orEmpty()) else null)
                    }))
                    setStatus("${r.changes.size} $what${limitText(r)}${filterText()} · ${now()}")
                }.onFailure {
                    tree.setChanges(emptyList(), "Error: ${it.message}")
                    setStatus("Load failed at ${now()}")
                }
            }, project.disposed)
        }
    }

    abstract fun refresh()

    /** Orders the nodes before they are shown; the server order by default. */
    protected open fun arrange(nodes: List<ChangeNode>): List<ChangeNode> = nodes

    protected open fun onWorkspaceChanged() = refresh()

    override fun dispose() {}

    /** The magnifier: shows the condition filter bar (search), hides and clears it when toggled off. */
    private inner class SearchToggle : DumbAwareToggleAction("Filter", "Filter changelists by description, author, workspace, path…", AllIcons.Actions.Search) {
        override fun getActionUpdateThread() = ActionUpdateThread.EDT
        override fun isSelected(e: AnActionEvent) = filterBar.isVisible
        override fun setSelected(e: AnActionEvent, state: Boolean) {
            filterBar.isVisible = state
            if (state) filterBar.focusFirst() else if (!filter.isEmpty) applyFilter(ChangeFilter())
        }
    }

    /** A toolbar drop-down that picks one of [values]. */
    protected inner class ScopeAction<T>(private val values: List<T>, private val get: () -> T, private val set: (T) -> Unit) : ComboBoxAction() {
        override fun getActionUpdateThread() = ActionUpdateThread.EDT
        override fun update(e: AnActionEvent) { e.presentation.text = get().toString() }
        override fun createPopupActionGroup(button: JComponent, context: com.intellij.openapi.actionSystem.DataContext) =
            DefaultActionGroup(values.map { v -> DumbAwareAction.create(v.toString()) { set(v); refresh() } })
    }
}

/**
 * Pending changelists. "This workspace" is polled every few seconds; the other scopes query the
 * server when refreshed. Shelved changes appear here with a shelf icon.
 */
class PendingPanel(project: Project) : ChangesPanel(project, "pending") {
    private val props get() = PropertiesComponent.getInstance(project)
    private var scope: PendingScope =
        runCatching { PendingScope.valueOf(props.getValue("p4deck.scope.pending", "WORKSPACE")) }.getOrDefault(PendingScope.WORKSPACE)
    private var sort = ChangeSort.load(project, "pending")

    init {
        init(listOf(
            ScopeAction(PendingScope.entries, { scope }) { scope = it; props.setValue("p4deck.scope.pending", it.name) },
            SortAction(ChangeSort.entries - ChangeSort.RECENT, { sort }) {
                sort = it
                ChangeSort.save(project, "pending", it)
                tree.setChanges(arrange(tree.changeNodes()))
            },
            WorkspaceComboAction(project),
            ActionManager.getInstance().getAction("P4Deck.NewChangelist"),
        ))
        project.messageBus.connect(this).subscribe(PendingListener.TOPIC, PendingListener { snapshot ->
            ApplicationManager.getApplication().invokeLater({
                if (scope == PendingScope.WORKSPACE) show(snapshot) else updateLocalDetails(snapshot)
            }, project.disposed)
        })
        P4Service.getInstance(project).startPolling()
        refresh()
    }

    /** In the wider scopes, keeps the open files (and so the icons) of this workspace's changes current. */
    private fun updateLocalDetails(snapshot: PendingSnapshot) {
        val byNumber = snapshot.changes.associateBy { it.number }
        for (node in tree.changeNodes()) {
            val change = byNumber[node.change.number] ?: continue
            val files = snapshot.files[change.number].orEmpty()
            if (node.details?.files != files) node.details = ChangeDetails(node.change, ChangeKind.PENDING_LOCAL, files)
        }
        tree.component.repaint()
    }

    private fun show(snapshot: PendingSnapshot) {
        val nodes = arrange(snapshot.changes
            .filter { filter.matches(it, snapshot.files[it.number]) }
            .map { ChangeNode(it, ChangeDetails(it, ChangeKind.PENDING_LOCAL, snapshot.files[it.number].orEmpty())) })
        tree.setChanges(nodes, snapshot.error?.let { "Error: $it" })
        val fileCount = snapshot.files.values.sumOf { it.size }
        setStatus(if (snapshot.error != null) "Refresh failed at ${now()}" else
            "${nodes.size} of ${snapshot.changes.size} changelists · $fileCount open files${filterText()} · live, changed ${now()}")
    }

    override fun refresh() {
        if (scope == PendingScope.WORKSPACE) {
            show(P4Service.getInstance(project).pending)
            ApplicationManager.getApplication().executeOnPooledThread { P4Service.getInstance(project).refreshPending(force = true) }
        } else {
            load("pending changelists") { P4Service.getInstance(project).queryPending(scope, filter, limit()) }
        }
    }

    override fun arrange(nodes: List<ChangeNode>) = sort.sort(nodes) { it.change }

    // The polled snapshot already refreshes the workspace scope.
    override fun onWorkspaceChanged() {
        if (scope != PendingScope.WORKSPACE) refresh()
    }
}

/** Submitted changelists, like P4V's Submitted tab. Loaded when the tab is first shown. */
class SubmittedPanel(project: Project) : ChangesPanel(project, "submitted") {
    private val props get() = PropertiesComponent.getInstance(project)
    private var scope: SubmittedScope =
        runCatching { SubmittedScope.valueOf(props.getValue("p4deck.scope.submitted", "WORKSPACE")) }.getOrDefault(SubmittedScope.WORKSPACE)
    @Volatile private var loaded = false

    init {
        init(listOf(
            ScopeAction(SubmittedScope.entries, { scope }) { scope = it; props.setValue("p4deck.scope.submitted", it.name) },
            WorkspaceComboAction(project),
        ))
        setStatus("Not loaded yet")
    }

    fun loadOnce() {
        if (!loaded) refresh()
    }

    override fun refresh() {
        loaded = true
        load("submitted changes") { P4Service.getInstance(project).querySubmitted(scope, filter, limit()) }
    }

    override fun onWorkspaceChanged() {
        if (loaded) refresh()
    }
}
