package dev.p4deck.ui

import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import com.intellij.icons.AllIcons
import com.intellij.ide.util.PropertiesComponent
import com.intellij.openapi.Disposable
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.DefaultActionGroup
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.SimpleToolWindowPanel
import com.intellij.openapi.util.Disposer
import com.intellij.ui.JBSplitter
import com.intellij.ui.OnePixelSplitter
import com.intellij.ui.ScrollPaneFactory
import com.intellij.ui.SearchTextField
import com.intellij.ui.components.JBTextArea
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.tree.TreeUtil
import dev.p4deck.actions.GoToChangelistAction
import dev.p4deck.p4.ChangeDetails
import dev.p4deck.p4.ChangeKind
import dev.p4deck.p4.Changelist
import dev.p4deck.p4.P4Service
import dev.p4deck.p4.WorkspaceListener
import dev.p4deck.settings.P4DeckSettings
import dev.p4deck.util.notifyError
import java.awt.BorderLayout
import java.awt.event.KeyAdapter
import java.awt.event.KeyEvent
import java.text.SimpleDateFormat
import java.util.Date
import javax.swing.JPanel

/**
 * The Lookup tab: changelists you looked at, newest first, kept across restarts. A changelist
 * lands here from the number field at the top, Go to Changelist, a double-click on a changelist in
 * Pending or Submitted, or "Add to Lookup" in the context menu. The lower pane shows the full
 * description of the selected changelist.
 */
class LookupPanel(private val project: Project) : SimpleToolWindowPanel(true, true), Disposable {
    val tree = ChangeTree(project)
    private val props get() = PropertiesComponent.getInstance(project)
    /** Most recently looked up first; [sort] decides the order shown. */
    private val entries = mutableListOf<Changelist>()
    private var sort = ChangeSort.load(project, "lookup")

    private val input = SearchTextField(false).apply {
        textEditor.emptyText.text = "Changelist number, then Enter"
        textEditor.addKeyListener(object : KeyAdapter() {
            override fun keyPressed(e: KeyEvent) {
                if (e.keyCode != KeyEvent.VK_ENTER) return
                val number = text.trim()
                if (number == "default" || number.toLongOrNull() != null) {
                    GoToChangelistAction.goTo(project, number)
                    text = ""
                }
                e.consume()
            }
        })
    }

    private val description = JBTextArea().apply {
        isEditable = false
        lineWrap = true
        wrapStyleWord = true
        border = JBUI.Borders.empty(6)
        emptyText.text = "Select a changelist to see its description"
    }
    private val diffPreview = DiffPreviewPanel(project, tree)
    private val previewSplitter = OnePixelSplitter(false, "p4deck.diffPreview.proportion.lookup", 0.35f)

    init {
        Disposer.register(this, diffPreview)
        val group = DefaultActionGroup().apply {
            add(DumbAwareAction.create("Look Up Changelist", AllIcons.Actions.Find) { focusInput() })
            add(SortAction(ChangeSort.entries, { sort }) {
                sort = it
                ChangeSort.save(project, "lookup", it)
                rebuild()
            })
            add(DumbAwareAction.create("Refresh Selected", AllIcons.Actions.Refresh) { refreshSelected() })
            add(DumbAwareAction.create("Show Diff", AllIcons.Actions.Diff) { tree.showDiff() })
            addSeparator()
            add(DumbAwareAction.create("Remove from Lookup", AllIcons.General.Remove) { removeSelected() })
            add(DumbAwareAction.create("Clear Lookup", AllIcons.Actions.GC) { clear() })
            addSeparator()
            add(DiffPreviewToggle(project))
            add(DumbAwareAction.create("Expand All", AllIcons.Actions.Expandall) { tree.expandAll() })
            add(DumbAwareAction.create("Collapse All", AllIcons.Actions.Collapseall) { TreeUtil.collapseAll(tree.component, 0) })
        }
        val toolbar = ActionManager.getInstance().createActionToolbar("P4DeckLookupToolbar", group, true)
        toolbar.targetComponent = tree.component
        setToolbar(toolbar.component)

        tree.installPopup(DefaultActionGroup().apply {
            addAll(ChangeActions(project, tree).group())
            addSeparator()
            add(DumbAwareAction.create("Remove from Lookup", AllIcons.General.Remove) { removeSelected() })
        })
        tree.component.addTreeSelectionListener { showDescription() }

        val splitter = JBSplitter(true, 0.65f).apply {
            firstComponent = ScrollPaneFactory.createScrollPane(tree.component, true)
            secondComponent = ScrollPaneFactory.createScrollPane(description, true)
        }
        val leftPane = JPanel(BorderLayout()).apply {
            add(JPanel(BorderLayout()).apply {
                border = JBUI.Borders.empty(2, 4)
                add(input, BorderLayout.CENTER)
            }, BorderLayout.NORTH)
            add(splitter, BorderLayout.CENTER)
        }
        previewSplitter.firstComponent = leftPane
        updateDiffPreview()
        setContent(previewSplitter)

        entries += load()
        rebuild()
        // Pending/shelved state depends on the workspace: reload files lazily after a switch.
        project.messageBus.connect(this).subscribe(WorkspaceListener.TOPIC, WorkspaceListener {
            ApplicationManager.getApplication().invokeLater({ rebuild(keepDetails = false) }, project.disposed)
        })
    }

    fun updateDiffPreview() {
        val show = P4DeckSettings.getInstance().state.showDiffPreview
        previewSplitter.secondComponent = if (show) diffPreview.component else null
        diffPreview.active = show
    }

    fun focusInput() {
        input.textEditor.requestFocusInWindow()
    }

    /** Adds (or moves to the top) a changelist and selects it. */
    fun add(details: ChangeDetails) {
        val number = details.change.number
        entries.removeAll { it.number == number }
        entries.add(0, details.change)
        while (entries.size > MAX_ENTRIES) entries.removeAt(entries.lastIndex)
        save()
        rebuild(fresh = details)
        tree.select(number)
        showDescription()
    }

    private fun rebuild(fresh: ChangeDetails? = null, keepDetails: Boolean = true) {
        val known = if (keepDetails) tree.changeNodes().associate { it.change.number to it.details } else emptyMap()
        tree.setChanges(sort.sort(entries) { it }.map { c ->
            ChangeNode(c, if (c.number == fresh?.change?.number) fresh else known[c.number])
        }, if (entries.isEmpty()) "Type a changelist number above, or double-click a changelist in Pending or Submitted" else null)
    }

    private fun refreshSelected() {
        val numbers = tree.component.selectionPaths.orEmpty()
            .mapNotNull { (it.lastPathComponent as? ChangeNode) ?: (it.lastPathComponent as? FileNode)?.changeNode }
            .map { it.change.number }.distinct()
        if (numbers.isEmpty()) return
        ApplicationManager.getApplication().executeOnPooledThread {
            val results = numbers.map { n -> runCatching { P4Service.getInstance(project).describe(n, useCache = false) } }
            ApplicationManager.getApplication().invokeLater({
                results.forEach { r ->
                    r.onSuccess { d ->
                        val i = entries.indexOfFirst { it.number == d.change.number }
                        if (i >= 0) entries[i] = d.change
                        save()
                        rebuild(fresh = d)
                    }.onFailure { notifyError(project, "Cannot refresh changelist", it) }
                }
                showDescription()
            }, project.disposed)
        }
    }

    private fun removeSelected() {
        val numbers = tree.component.selectionPaths.orEmpty()
            .mapNotNull { it.lastPathComponent as? ChangeNode }.map { it.change.number }.toSet()
        if (numbers.isEmpty()) return
        entries.removeAll { it.number in numbers }
        save()
        rebuild()
        showDescription()
    }

    private fun clear() {
        entries.clear()
        save()
        rebuild()
        showDescription()
    }

    private fun showDescription() {
        val node = tree.selectedChange()
        if (node == null) {
            description.text = ""
            return
        }
        val c = node.change
        val kind = when (node.details?.kind) {
            ChangeKind.PENDING_LOCAL -> "pending in this workspace"
            ChangeKind.SHELVED -> "pending in ${c.client}, shelved"
            ChangeKind.PENDING_REMOTE -> "pending in ${c.client}, not shelved"
            ChangeKind.SUBMITTED -> "submitted"
            null -> c.status
        }
        val time = if (c.time > 0) SimpleDateFormat("yyyy-MM-dd HH:mm").format(Date(c.time * 1000)) else ""
        description.text = listOf("Change ${c.number}", kind, c.user, c.client, time)
            .filter { it.isNotBlank() }.joinToString(" · ") + "\n\n" + c.description.trim()
        description.caretPosition = 0
    }

    private fun load(): List<Changelist> = runCatching {
        Gson().fromJson<List<Changelist>>(props.getValue(KEY) ?: return emptyList(), object : TypeToken<List<Changelist>>() {}.type)
            .orEmpty().filter { it.number.isNotEmpty() }
    }.getOrDefault(emptyList())

    private fun save() = props.setValue(KEY, Gson().toJson(entries))

    override fun dispose() {}

    companion object {
        private const val KEY = "p4deck.lookup"
        private const val MAX_ENTRIES = 50
    }
}
