package dev.p4deck.ui

import com.intellij.icons.AllIcons
import com.intellij.ide.BrowserUtil
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.CommonShortcuts
import com.intellij.openapi.actionSystem.DefaultActionGroup
import com.intellij.openapi.ide.CopyPasteManager
import com.intellij.openapi.progress.ProgressIndicator
import com.intellij.openapi.progress.Task
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.ui.popup.JBPopupFactory
import dev.p4deck.diff.RevisionDiffs
import dev.p4deck.p4.ChangeDetails
import dev.p4deck.p4.ChangeFile
import dev.p4deck.p4.ChangeKind
import dev.p4deck.p4.Changelist
import dev.p4deck.p4.P4Ops
import dev.p4deck.p4.P4Service
import dev.p4deck.query.ChangeFilter
import dev.p4deck.query.Condition
import dev.p4deck.query.Field
import dev.p4deck.query.Op
import dev.p4deck.review.ReviewPanel
import dev.p4deck.review.ReviewStore
import dev.p4deck.swarm.SwarmOps
import dev.p4deck.swarm.SwarmService
import dev.p4deck.util.notifyError
import dev.p4deck.util.notifyInfo
import java.awt.datatransfer.StringSelection
import java.nio.file.Files
import javax.swing.Icon

/** The changelist context menu, modelled on P4V's. */
class ChangeActions(private val project: Project, private val tree: ChangeTree) {
    private val service get() = P4Service.getInstance(project)

    private val change get() = tree.selectedChange()
    private val details get() = change?.details
    private val isLocal get() = details?.kind == ChangeKind.PENDING_LOCAL
    private val isNumbered get() = change?.change?.isDefault == false
    private val localFiles get() = tree.selectedFiles().filter { it.changeNode?.details?.kind == ChangeKind.PENDING_LOCAL }

    fun group(): DefaultActionGroup = DefaultActionGroup().apply {
        add(action("Show Diff", AllIcons.Actions.Diff, { change != null }) { tree.showDiff() })
        add(action("Open Source File", AllIcons.Actions.EditSource, { tree.selectedFiles().isNotEmpty() }) { tree.openSelectedFiles() }.also {
            it.registerCustomShortcutSet(CommonShortcuts.getEditSource(), tree.component)
        })
        add(action("Compare with Revision…", AllIcons.Actions.Diff, { revisionCompareTarget() != null }) { compareWithRevision() })
        add(action("Open This Revision (Read-only)", AllIcons.Actions.Preview, { tree.selectedFiles().size == 1 && tree.selectedRevisionSpec() != null }) { openRevision() })
        add(action("Changelist Details…", AllIcons.Actions.Properties, { change != null }) { showDetails() })
        add(action("Add to Lookup", AllIcons.Actions.Find, { change != null }) {
            P4DeckUi.getInstance(project).showInLookup(change!!)
        })
        add(action("Show Review Walkthrough", AllIcons.Actions.ListFiles, { tree.selectedFiles().isEmpty() && reviewFile() != null }) {
            ReviewPanel.loadReview(project, reviewFile()!!)
        })
        add(action("Show File History", AllIcons.Vcs.History, { tree.selectedFiles().size == 1 }) { showFileHistory() })
        addSeparator()
        add(action("New Changelist…", AllIcons.General.Add, { true }) { newChange() })
        add(action("Edit Description…", AllIcons.Actions.Edit, { isLocal && isNumbered && tree.selectedFiles().isEmpty() }) { editDescription() })
        add(action("Move Files to Changelist…", AllIcons.Actions.Forward, { localFiles.isNotEmpty() }) { moveFiles() })
        addSeparator()
        add(action("Shelve Files", AllIcons.Vcs.ShelveSilent, { isLocal && isNumbered }) { shelve() })
        add(action("Unshelve Files", AllIcons.Vcs.Unshelve, { change?.change?.shelved == true && isNumbered }) { unshelve() })
        add(action("Delete Shelved Files…", AllIcons.Actions.GC, { isLocal && change?.change?.shelved == true }) { deleteShelf() })
        add(swarmGroup())
        addSeparator()
        add(action("Revert Unchanged Files", AllIcons.Actions.Rollback, { isLocal && tree.selectedFiles().isEmpty() }) { revertUnchanged() })
        add(action("Revert…", AllIcons.Actions.Rollback, { isLocal }) { revert() })
        add(action("Submit…", AllIcons.Actions.Commit, { isLocal && isNumbered && tree.selectedFiles().isEmpty() }) { submit() })
        add(action("Delete Changelist…", AllIcons.Actions.Cancel, { isLocal && isNumbered && details?.files?.isEmpty() == true }) { deleteChange() })
        addSeparator()
        add(action("Copy Change Number", null, { isNumbered }) { copy(change!!.change.number) })
        add(action("Copy Description", null, { change != null }) { copy(change!!.change.description) })
        add(action("Copy Depot Path", null, { tree.selectedFiles().isNotEmpty() }) {
            copy(tree.selectedFiles().joinToString("\n") { it.file.depotPath })
        })
    }

    // Swarm -------------------------------------------------------------------------------------

    private val swarm get() = SwarmService.getInstance(project)
    private val review get() = change?.change?.let { swarm.cachedReview(it) }
    private val canReview get() = isLocal && isNumbered && tree.selectedFiles().isEmpty()

    private fun swarmGroup() = DefaultActionGroup("Swarm", true).apply {
        templatePresentation.icon = P4DeckIcons.reviewBadge("needsReview")
        add(action("Open Review in Browser", AllIcons.General.Web, { review != null }) {
            swarm.reviewUrl(review!!.id)?.let(BrowserUtil::browse)
        })
        add(action("Update Review…", AllIcons.Actions.Refresh, { canReview && review != null }) { swarmUpdate() })
        add(action("Request Review…", AllIcons.Actions.AddList, { canReview && review == null && swarm.baseUrl != null }) { swarmRequest() })
        add(action("Refresh Review State", null, { isNumbered }) {
            swarm.invalidate(number())
            tree.component.repaint()
        })
    }

    private fun swarmUpdate() {
        val n = number()
        val r = review!!
        if (Messages.showOkCancelDialog(project,
                "Shelve the open files of change $n (replacing its shelf) and add them to review ${r.id} as a new version?",
                "Update Swarm Review", "Update", Messages.getCancelButton(), P4DeckIcons.reviewBadge(r.state)) != Messages.OK) return
        swarmTask("Updating review ${r.id}") { SwarmOps.update(project, n) }
    }

    private fun swarmRequest() {
        val n = number()
        if (Messages.showOkCancelDialog(project,
                "Shelve the open files of change $n and request a Swarm review of them?",
                "Request Swarm Review", "Request Review", Messages.getCancelButton(), P4DeckIcons.reviewBadge("needsReview")) != Messages.OK) return
        swarmTask("Requesting review of $n") { SwarmOps.request(project, n) }
    }

    private fun swarmTask(title: String, body: () -> SwarmOps.Result) {
        object : Task.Backgroundable(project, title, false) {
            var result: SwarmOps.Result? = null
            override fun run(indicator: ProgressIndicator) { result = body() }
            override fun onSuccess() {
                result?.let { notifyInfo(project, it.message + (it.url?.let { u -> " — $u" } ?: "")) }
                service.changed()
                tree.component.repaint()
            }
            override fun onThrowable(error: Throwable) {
                notifyError(project, "$title failed", error)
                service.changed()
            }
        }.queue()
    }

    private fun action(text: String, icon: Icon?, enabled: () -> Boolean, run: () -> Unit) = object : DumbAwareAction(text, null, icon) {
        override fun getActionUpdateThread() = ActionUpdateThread.EDT
        override fun update(e: AnActionEvent) { e.presentation.isEnabled = enabled() }
        override fun actionPerformed(e: AnActionEvent) = run()
    }

    /** Runs a p4 operation in the background, then refreshes all views. */
    private fun p4(title: String, success: String? = null, body: (P4Ops) -> Unit) {
        object : Task.Backgroundable(project, title, false) {
            override fun run(indicator: ProgressIndicator) = body(P4Ops(service))
            override fun onSuccess() {
                success?.let { notifyInfo(project, it) }
                service.changed()
            }
            override fun onThrowable(error: Throwable) {
                notifyError(project, "$title failed", error)
                service.changed()
            }
        }.queue()
    }

    private fun number() = change!!.change.number

    /** The review p4review wrote for the selected changelist, when there is one. */
    private fun reviewFile() = change?.change?.takeIf { !it.isDefault }?.let { ReviewStore.defaultReviewFile(it.number) }?.takeIf { Files.isRegularFile(it) }

    private fun newChange() = dev.p4deck.actions.NewChangelistAction.create(project)

    private fun editDescription() {
        val n = number()
        val c = change!!
        val sub = listOf(c.change.user, c.change.client, c.details?.let { "${it.files.size} file(s)" }.orEmpty()).filter { it.isNotBlank() }.joinToString(" · ")
        val text = DescriptionDialog.ask(project, "Edit Changelist", "Change $n", sub, c.change.description.trimEnd()) ?: return
        if (text.isBlank()) return
        p4("Updating change $n") { ops -> ops.editDescription(n, text) }
    }

    private fun moveFiles() {
        val files = localFiles.map { it.file.depotPath }
        val current = localFiles.first().changeNode?.change?.number
        val targets = service.pending.changes.filter { it.number != current }
        val newItem = Changelist("new", "", "", "", "pending", 0, false)
        val items = listOf(newItem) + targets
        JBPopupFactory.getInstance().createPopupChooserBuilder(items)
            .setTitle("Move ${files.size} File(s) to Changelist")
            .setRenderer(com.intellij.ui.SimpleListCellRenderer.create("") { c ->
                when {
                    c.number == "new" -> "New changelist…"
                    c.isDefault -> "default"
                    else -> "${c.number}  ${c.title}"
                }
            })
            .setNamerForFiltering { "${it.number} ${it.title}" }
            .setItemChosenCallback { target ->
                if (target.number == "new") {
                    val text = DescriptionDialog.ask(project, "New Changelist", "New changelist", "Move ${files.size} file(s) into a new pending changelist")
                    if (!text.isNullOrBlank()) p4("Moving files") { ops -> ops.move(files, ops.newChange(text)) }
                } else {
                    p4("Moving files") { ops -> ops.move(files, target.number) }
                }
            }
            .createPopup()
            .showInFocusCenter()
    }

    private fun shelve() {
        val n = number()
        val selected = localFiles.map { it.file.depotPath }
        if (change!!.change.shelved && selected.isEmpty() &&
            Messages.showYesNoDialog(project, "Change $n already has shelved files. Replace the shelf with the current files?",
                "Shelve Files", Messages.getQuestionIcon()) != Messages.YES) return
        p4("Shelving change $n", "Shelved change $n") { ops ->
            if (selected.isEmpty()) ops.shelve(n) else ops.shelveFiles(n, selected)
        }
    }

    private fun unshelve() {
        val n = number()
        val target = if (isLocal) n else "default"
        p4("Unshelving change $n", "Unshelved change $n into ${if (target == "default") "the default changelist" else "change $target"}") { ops ->
            ops.unshelve(n, target)
        }
    }

    private fun deleteShelf() {
        val n = number()
        if (Messages.showYesNoDialog(project, "Delete the shelved files of change $n? This cannot be undone.",
                "Delete Shelved Files", Messages.getWarningIcon()) != Messages.YES) return
        p4("Deleting shelf of $n") { ops -> ops.deleteShelf(n) }
    }

    private fun revertUnchanged() {
        val n = change!!.change.number
        p4("Reverting unchanged files in $n") { ops -> ops.revertUnchanged(n) }
    }

    private fun revert() {
        val n = change!!.change.number
        val files = localFiles.map { it.file.depotPath }
        val what = if (files.isEmpty()) "all ${details?.files?.size ?: 0} files of ${if (n == "default") "the default changelist" else "change $n"}" else "${files.size} file(s)"
        if (Messages.showYesNoDialog(project, "Revert $what? Local edits will be lost.", "Revert", Messages.getWarningIcon()) != Messages.YES) return
        p4("Reverting") { ops -> ops.revert(n, files.ifEmpty { null }) }
    }

    private fun submit() {
        val n = number()
        val count = details?.files?.size ?: 0
        if (Messages.showYesNoDialog(project, "Submit change $n ($count files) to the depot?\n\n${change!!.change.title}",
                "Submit", Messages.getQuestionIcon()) != Messages.YES) return
        var submitted = n
        object : Task.Backgroundable(project, "Submitting change $n", false) {
            override fun run(indicator: ProgressIndicator) { submitted = P4Ops(service).submit(n) }
            override fun onSuccess() { notifyInfo(project, "Submitted as change $submitted"); service.changed() }
            override fun onThrowable(error: Throwable) { notifyError(project, "Submit failed", error); service.changed() }
        }.queue()
    }

    private fun deleteChange() {
        val n = number()
        if (Messages.showYesNoDialog(project, "Delete empty change $n?", "Delete Changelist", Messages.getQuestionIcon()) != Messages.YES) return
        p4("Deleting change $n") { ops -> ops.deleteChange(n) }
    }

    private fun openRevision() {
        val f = tree.selectedFiles().singleOrNull()?.file ?: return
        tree.openRevision(f, tree.selectedRevisionSpec() ?: return)
    }

    /** The file and its changelist for Compare with Revision: a text file with content on the right side. */
    private fun revisionCompareTarget(): kotlin.Pair<ChangeFile, ChangeDetails>? {
        val node = tree.selectedFiles().singleOrNull() ?: return null
        val details = node.changeNode?.details ?: return null
        if (node.file.isBinary || node.file.isDelete || details.kind == ChangeKind.PENDING_REMOTE) return null
        return node.file to details
    }

    private fun compareWithRevision() {
        val (file, details) = revisionCompareTarget() ?: return
        RevisionDiffs.pickRevision(project, file.depotPath, file.rev.takeIf { it > 0 }) { revision ->
            RevisionDiffs.open(project, details, file, "${file.depotPath}#${revision.rev}")
        }
    }

    /** Opens the details dialog, describing the changelist first when its files are not loaded yet. */
    private fun showDetails() {
        val node = change ?: return
        node.details?.let { ChangeDetailsDialog(project, it).show(); return }
        val n = node.change.number
        object : Task.Backgroundable(project, "Loading changelist $n", true) {
            var loaded: ChangeDetails? = null
            override fun run(indicator: ProgressIndicator) { loaded = service.describe(n) }
            override fun onSuccess() { loaded?.let { ChangeDetailsDialog(project, it).show() } }
            override fun onThrowable(error: Throwable) = notifyError(project, "Cannot load changelist $n", error)
        }.queue()
    }

    private fun showFileHistory() {
        val file = tree.selectedFiles().firstOrNull()?.file ?: return
        P4DeckUi.getInstance(project).showSubmitted(ChangeFilter(listOf(Condition(Field.PATH, Op.UNDER, file.depotPath))))
    }

    private fun copy(text: String) = CopyPasteManager.getInstance().setContents(StringSelection(text))
}
