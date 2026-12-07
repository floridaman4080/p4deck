package dev.p4deck.diff

import com.intellij.diff.DiffContentFactory
import com.intellij.diff.chains.DiffRequestProducer
import com.intellij.diff.contents.DiffContent
import com.intellij.diff.requests.DiffRequest
import com.intellij.diff.requests.MessageDiffRequest
import com.intellij.diff.requests.SimpleDiffRequest
import com.intellij.diff.util.DiffUserDataKeys
import com.intellij.diff.util.Side
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.fileTypes.FileType
import com.intellij.openapi.fileTypes.FileTypeManager
import com.intellij.openapi.progress.ProgressIndicator
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Pair
import com.intellij.openapi.util.UserDataHolder
import com.intellij.openapi.vfs.LocalFileSystem
import dev.p4deck.p4.ChangeDetails
import dev.p4deck.p4.ChangeFile
import dev.p4deck.p4.ChangeKind
import dev.p4deck.p4.Changelist
import dev.p4deck.p4.P4Service

/**
 * Produces the diff of one file in a changelist. Content is fetched lazily when the diff viewer
 * shows the file, so opening a chain over a large changelist is instant.
 *
 * - pending in this workspace: have revision vs. the local file (an editable, fully indexed document)
 * - shelved: base revision vs. `@=change`
 * - submitted: previous revision vs. submitted revision
 */
class P4DiffProducer(
    private val project: Project,
    private val change: Changelist,
    private val kind: ChangeKind,
    val file: ChangeFile,
    private val localPath: String?,
    /** 1-based line to scroll to, if any, on [scrollSide]. */
    private val scrollToLine: Int? = null,
    /** The whole changelist, for diff-to-diff navigation and the diff enhancements. */
    private val details: ChangeDetails? = null,
    /** A file spec (`//depot/file#3`) for the left side instead of the changelist's own base. */
    private val baseOverride: String? = null,
    private val scrollSide: Side = Side.RIGHT,
    private val isPreview: Boolean = false,
) : DiffRequestProducer {

    override fun getName(): String = file.depotPath

    override fun getContentType(): FileType = FileTypeManager.getInstance().getFileTypeByFileName(file.fileName)

    override fun process(context: UserDataHolder, indicator: ProgressIndicator): DiffRequest {
        val title = "${file.fileName} (${file.action}) — ${changeLabel()}"
        if (file.isBinary) {
            return MessageDiffRequest(title, "Binary file (${file.type}); no text diff.")
        }
        if (kind == ChangeKind.PENDING_REMOTE) {
            return MessageDiffRequest(title, "Pending in workspace ${change.client} without a shelf; content is not available.")
        }
        val service = P4Service.getInstance(project)
        val base = baseOverride ?: if (file.isAdd) null else baseSpec()
        val left = base?.let { revisionContent(service, it) } ?: DiffContentFactory.getInstance().createEmpty()
        indicator.checkCanceled()
        val right: DiffContent = when {
            file.isDelete -> DiffContentFactory.getInstance().createEmpty()
            kind == ChangeKind.PENDING_LOCAL -> localContent() ?: DiffContentFactory.getInstance().createEmpty()
            kind == ChangeKind.SHELVED -> revisionContent(service, "${file.depotPath}@=${change.number}")
            else -> revisionContent(service, "${file.depotPath}#${file.rev}")
        }
        val request = SimpleDiffRequest(title, left, right, base ?: "(new file)", rightTitle())
        scrollToLine?.let { request.putUserData(DiffUserDataKeys.SCROLL_TO_LINE, Pair.create(scrollSide, (it - 1).coerceAtLeast(0))) }
        details?.let { request.putUserData(P4DeckDiffInfo.KEY, P4DeckDiffInfo(it, file, baseOverride, isPreview)) }
        request.putUserData(DiffUserDataKeys.CONTEXT_ACTIONS, CONTEXT_ACTION_IDS.mapNotNull { ActionManager.getInstance().getAction(it) })
        return request
    }

    private fun baseSpec(): String? = when (kind) {
        ChangeKind.SUBMITTED -> if (file.rev > 1) "${file.depotPath}#${file.rev - 1}" else null
        else -> if (file.rev > 0) "${file.depotPath}#${file.rev}" else null
    }

    private fun rightTitle(): String = when (kind) {
        ChangeKind.PENDING_LOCAL -> localPath ?: "workspace"
        ChangeKind.SHELVED -> "${file.depotPath}@=${change.number} (shelf)"
        else -> "${file.depotPath}#${file.rev}"
    }

    private fun changeLabel(): String = if (change.isDefault) "default changelist" else "change ${change.number}"

    private fun revisionContent(service: P4Service, spec: String): DiffContent {
        val bytes = service.client.print(spec)
        return DiffContentFactory.getInstance().createFromBytes(project, bytes, getContentType(), file.fileName)
    }

    companion object {
        /** Shown in the diff toolbar. */
        private val CONTEXT_ACTION_IDS = listOf("P4Deck.ChangedSymbols", "P4Deck.DiffOptions")
    }

    private fun localContent(): DiffContent? {
        val path = localPath ?: return null
        val vFile = LocalFileSystem.getInstance().refreshAndFindFileByPath(path.replace('\\', '/')) ?: return null
        return DiffContentFactory.getInstance().create(project, vFile)
    }
}
