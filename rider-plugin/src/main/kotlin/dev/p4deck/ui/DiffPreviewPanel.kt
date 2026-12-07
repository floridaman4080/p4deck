package dev.p4deck.ui

import com.intellij.diff.DiffManager
import com.intellij.diff.DiffRequestPanel
import com.intellij.diff.requests.LoadingDiffRequest
import com.intellij.diff.requests.MessageDiffRequest
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.progress.ProcessCanceledException
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.progress.util.ProgressIndicatorBase
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.UserDataHolderBase
import com.intellij.util.Alarm
import dev.p4deck.diff.P4DiffProducer
import dev.p4deck.p4.ChangeDetails
import dev.p4deck.p4.ChangeFile
import dev.p4deck.p4.ChangeKind
import dev.p4deck.p4.P4Service
import java.util.concurrent.atomic.AtomicLong
import javax.swing.JComponent

/**
 * Embedded diff preview shown on the right side of a P4Deck panel when a file is selected in a
 * [ChangeTree]. Requests run asynchronously, cancel stale loads on fast selection changes, and
 * skip redundant reloads while the same file stays selected across background refreshes.
 */
class DiffPreviewPanel(
    private val project: Project,
    private val tree: ChangeTree,
) : Disposable {
    private data class PreviewKey(
        val changeNumber: String,
        val kind: ChangeKind,
        val client: String,
        val depotPath: String,
        val rev: Int,
        val action: String,
    )

    private val diffPanel: DiffRequestPanel = DiffManager.getInstance().createRequestPanel(project, this, null)
    private val loadingAlarm = Alarm(Alarm.ThreadToUse.SWING_THREAD, this)
    private val generation = AtomicLong(0)
    @Volatile private var currentIndicator: ProgressIndicatorBase? = null
    @Volatile private var disposed = false
    private var currentKey: PreviewKey? = null
    private var initializedEmpty = false

    val component: JComponent get() = diffPanel.component

    var active: Boolean = false
        set(value) {
            if (field == value) return
            field = value
            if (value) {
                updateFromSelection(force = true)
            } else {
                cancelPending()
                currentKey = null
            }
        }

    init {
        diffPanel.setRequest(MessageDiffRequest(EMPTY_MESSAGE))
        initializedEmpty = true
        tree.component.addTreeSelectionListener { updateFromSelection() }
    }

    fun updateFromSelection(force: Boolean = false) {
        if (!active || disposed) return
        val fileNode = tree.component.selectionPath?.lastPathComponent as? FileNode
        val details = fileNode?.changeNode?.details
        if (fileNode == null || details == null) {
            if (currentKey != null || !initializedEmpty) {
                cancelPending()
                currentKey = null
                initializedEmpty = true
                diffPanel.setRequest(MessageDiffRequest(EMPTY_MESSAGE))
            }
            return
        }
        show(details, fileNode.file, force)
    }

    private fun show(details: ChangeDetails, file: ChangeFile, force: Boolean) {
        val key = PreviewKey(
            details.change.number,
            details.kind,
            details.change.client,
            file.depotPath,
            file.rev,
            file.action,
        )
        if (!force && key == currentKey) return
        cancelPending()
        currentKey = key
        initializedEmpty = false
        val gen = generation.incrementAndGet()
        val indicator = ProgressIndicatorBase()
        currentIndicator = indicator

        loadingAlarm.addRequest({
            if (!disposed && active && generation.get() == gen) {
                diffPanel.setRequest(LoadingDiffRequest("${file.fileName} — loading…"))
            }
        }, LOADING_DELAY_MS)

        ApplicationManager.getApplication().executeOnPooledThread {
            if (disposed || indicator.isCanceled || generation.get() != gen) return@executeOnPooledThread
            val result = runCatching {
                var produced: com.intellij.diff.requests.DiffRequest? = null
                ProgressManager.getInstance().runProcess({
                    val local = P4Service.getInstance(project).localPaths(listOf(file.depotPath))[file.depotPath]
                    indicator.checkCanceled()
                    val producer = P4DiffProducer(
                        project,
                        details.change,
                        details.kind,
                        file,
                        local,
                        details = details,
                        isPreview = true,
                    )
                    produced = producer.process(UserDataHolderBase(), indicator)
                }, indicator)
                produced!!
            }
            ApplicationManager.getApplication().invokeLater({
                if (disposed || !active || generation.get() != gen) return@invokeLater
                loadingAlarm.cancelAllRequests()
                result.onSuccess { request ->
                    diffPanel.setRequest(request)
                }.onFailure { error ->
                    if (error !is ProcessCanceledException) {
                        diffPanel.setRequest(MessageDiffRequest("Cannot load diff", error.message ?: error.toString()))
                    }
                }
            }, project.disposed)
        }
    }

    private fun cancelPending() {
        generation.incrementAndGet()
        loadingAlarm.cancelAllRequests()
        currentIndicator?.cancel()
        currentIndicator = null
    }

    override fun dispose() {
        disposed = true
        cancelPending()
    }

    companion object {
        private const val EMPTY_MESSAGE = "Select a file to preview diff"
        private const val LOADING_DELAY_MS = 120
    }
}
