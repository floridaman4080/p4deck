package dev.p4deck.diff

import com.intellij.diff.DiffContext
import com.intellij.diff.DiffExtension
import com.intellij.diff.FrameDiffTool
import com.intellij.diff.editor.ChainDiffVirtualFile
import com.intellij.diff.editor.DiffEditorViewerFileEditor
import com.intellij.diff.impl.CacheDiffRequestChainProcessor
import com.intellij.diff.requests.DiffRequest
import com.intellij.diff.tools.util.side.OnesideTextDiffViewer
import com.intellij.diff.tools.util.side.TwosideTextDiffViewer
import com.intellij.diff.util.DiffUserDataKeys
import com.intellij.diff.util.Side
import com.intellij.openapi.Disposable
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.actionSystem.ex.AnActionListener
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.editor.EditorFactory
import com.intellij.openapi.editor.ex.EditorEx
import com.intellij.openapi.editor.ScrollType
import com.intellij.openapi.editor.event.CaretEvent
import com.intellij.openapi.editor.event.CaretListener
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.fileEditor.OpenFileDescriptor
import com.intellij.openapi.fileEditor.FileEditorManagerEvent
import com.intellij.openapi.fileEditor.FileEditorManagerListener
import com.intellij.openapi.fileEditor.TextEditor
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.util.Key
import com.intellij.openapi.util.Pair
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.util.Alarm
import dev.p4deck.p4.ChangeDetails
import dev.p4deck.p4.ChangeFile
import dev.p4deck.settings.P4DeckSettings
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.lang.ref.WeakReference
import javax.swing.SwingUtilities

/** Which changelist file a diff request or diff editor shows. */
data class P4DeckDiffInfo(
    val details: ChangeDetails,
    val file: ChangeFile,
    /** The left side when it is not the changelist's own base (Compare with Revision). */
    val base: String? = null,
    /** True when shown in the tool window's embedded preview pane rather than an editor diff tab. */
    val isPreview: Boolean = false,
) {
    val sessionKey: String get() = "${details.kind}:${details.change.number}:${details.change.client}" + (base?.let { ":$it" } ?: "")

    companion object {
        val KEY: Key<P4DeckDiffInfo> = Key.create("p4deck.diff.info")
        /** Which side of the diff an editor shows. */
        val SIDE: Key<Side> = Key.create("p4deck.diff.side")
    }
}

/** A position for Back / Forward: a side of a changelist diff, or a normal editor. */
sealed interface DiffPlace {
    data class InDiff(val details: ChangeDetails, val file: ChangeFile, val side: Side, val offset: Int, val base: String? = null) : DiffPlace {
        val key: String get() = P4DeckDiffInfo(details, file, base).sessionKey
    }

    data class InEditor(val file: VirtualFile, val offset: Int) : DiffPlace
}

/**
 * Keeps track of the open changelist diff tabs:
 *
 * - Opening the diff of a changelist that already has a tab reuses it and switches to the file.
 * - Ctrl+B / Ctrl+Click (or any Go to … action) from a diff editor into another file of the same
 *   changelist opens that file's diff at the target line instead of a plain editor.
 * - Those jumps are remembered, so Back / Forward (the IDE's own shortcuts, see [DiffBackAction])
 *   return to the exact side and position of the diff the jump started from.
 */
@Service(Service.Level.PROJECT)
class DiffSessions(private val project: Project) : Disposable {
    private class Session(val details: ChangeDetails, val file: ChainDiffVirtualFile, val localPaths: Map<String, String>)

    /** The viewer a changelist diff shows now and its file; kept apart from [Session] because the
     *  first viewer is created before the tab's session is registered. */
    private class Shown(val viewer: WeakReference<FrameDiffTool.DiffViewer>, val depotPath: String)

    private data class Intent(val info: P4DeckDiffInfo, val time: Long)

    /** A Back / Forward step; Back from a normal editor only applies while it shows [landedFile]. */
    private class Step(val place: DiffPlace, var landedFile: VirtualFile? = null)

    private val sessions = HashMap<String, Session>()
    private val shown = HashMap<String, Shown>()
    /** Session key + depot path → 0-based line to show when that file's viewer is created. */
    private val pendingScroll = HashMap<kotlin.Pair<String, String>, kotlin.Pair<Side, Int>>()
    private var intent: Intent? = null
    /** The origin of a jump that has been started but has not happened yet. */
    private var armed: DiffPlace.InDiff? = null
    private val pendingPlace = HashMap<kotlin.Pair<String, String>, DiffPlace.InDiff>()
    private val backSteps = ArrayDeque<Step>()
    private val forwardSteps = ArrayDeque<Step>()
    private val openedAt = HashMap<VirtualFile, Long>()
    private val alarm = Alarm(Alarm.ThreadToUse.SWING_THREAD, this)

    init {
        val connection = project.messageBus.connect(this)
        connection.subscribe(FileEditorManagerListener.FILE_EDITOR_MANAGER, object : FileEditorManagerListener {
            override fun fileOpened(source: FileEditorManager, file: VirtualFile) {
                openedAt[file] = System.currentTimeMillis()
            }

            override fun selectionChanged(event: FileEditorManagerEvent) = onSelectionChanged(event)
        })
        ApplicationManager.getApplication().messageBus.connect(this).subscribe(AnActionListener.TOPIC, object : AnActionListener {
            override fun beforeActionPerformed(action: AnAction, event: AnActionEvent) {
                if (event.project != project) return
                val editor = event.getData(CommonDataKeys.EDITOR) ?: return
                val info = editor.getUserData(P4DeckDiffInfo.KEY) ?: return
                val id = ActionManager.getInstance().getId(action) ?: return
                if (NAVIGATION_WORDS.any { id.contains(it, ignoreCase = true) }) markIntent(info, editor)
            }
        })
    }

    /**
     * A Go to … action or Ctrl+Click in a diff editor: arms a Back step from [offset] (the caret by
     * default). The step is only recorded when a jump follows ([commitJump]), so clicks that do not
     * navigate leave no step behind.
     */
    private fun markIntent(info: P4DeckDiffInfo, editor: Editor, offset: Int = editor.caretModel.offset) {
        intent = Intent(info, System.currentTimeMillis())
        armed = (placeOf(editor) as? DiffPlace.InDiff)?.copy(offset = offset)
    }

    private fun commitJump() {
        val from = armed ?: return
        armed = null
        val current = intent ?: return
        if (System.currentTimeMillis() - current.time > INTENT_MILLIS) return
        if (backSteps.lastOrNull()?.place != from) backSteps.addLast(Step(from))
        while (backSteps.size > MAX_STEPS) backSteps.removeFirst()
        forwardSteps.clear()
    }

    /** A caret move in a diff editor completes an armed jump when it leaves the origin's line. */
    private fun onCaretMoved(editor: Editor) {
        val from = armed ?: return
        val here = placeOf(editor) as? DiffPlace.InDiff ?: return
        val sameLine = here.key == from.key && here.file.depotPath == from.file.depotPath && here.side == from.side &&
            editor.document.getLineNumber(here.offset) == editor.document.getLineNumber(from.offset.coerceIn(0, editor.document.textLength))
        if (!sameLine) commitJump()
    }

    private fun placeOf(editor: Editor): DiffPlace? {
        val info = editor.getUserData(P4DeckDiffInfo.KEY)
        if (info != null) {
            return DiffPlace.InDiff(info.details, info.file, editor.getUserData(P4DeckDiffInfo.SIDE) ?: Side.RIGHT, editor.caretModel.offset, info.base)
        }
        val file = FileDocumentManager.getInstance().getFile(editor.document) ?: return null
        return DiffPlace.InEditor(file, editor.caretModel.offset)
    }

    private fun isDiffEditor(editor: Editor) = editor.getUserData(P4DeckDiffInfo.KEY) != null

    fun canGoBack(editor: Editor): Boolean {
        val step = backSteps.lastOrNull() ?: return false
        return isDiffEditor(editor) ||
            (step.landedFile != null && step.landedFile == FileDocumentManager.getInstance().getFile(editor.document))
    }

    fun canGoForward(editor: Editor): Boolean = forwardSteps.isNotEmpty() && isDiffEditor(editor)

    fun goBack(editor: Editor) {
        armed = null
        val here = placeOf(editor)
        var step = backSteps.removeLastOrNull() ?: return
        // Skip steps that would not move (a Go to … action that did not navigate).
        while (step.place == here && backSteps.isNotEmpty()) step = backSteps.removeLast()
        here?.let { forwardSteps.addLast(Step(it)) }
        show(step.place)
    }

    fun goForward(editor: Editor) {
        armed = null
        val step = forwardSteps.removeLastOrNull() ?: return
        placeOf(editor)?.let { backSteps.addLast(Step(it, (step.place as? DiffPlace.InEditor)?.file)) }
        show(step.place)
    }

    private fun show(place: DiffPlace) {
        when (place) {
            is DiffPlace.InEditor -> if (place.file.isValid) OpenFileDescriptor(project, place.file, place.offset).navigate(true)
            is DiffPlace.InDiff -> {
                // The diff editor that shows this side of the file, if one is open: select its tab and
                // move there. Otherwise switch the changelist diff to the file (or open it) first.
                val editor = openDiffEditor(place)
                if (editor != null) {
                    selectTabOf(editor)
                    moveTo(editor, place.offset)
                } else {
                    pendingPlace[place.key to place.file.depotPath] = place
                    when {
                        place.base != null -> RevisionDiffs.open(project, place.details, place.file, place.base)
                        !reuse(place.details, place.file, null) -> ChangeDiffs.show(project, place.details, place.file)
                    }
                }
            }
        }
    }

    private fun openDiffEditor(place: DiffPlace.InDiff): Editor? =
        EditorFactory.getInstance().allEditors.firstOrNull { e ->
            if (e.isDisposed || e.project != project) return@firstOrNull false
            val info = e.getUserData(P4DeckDiffInfo.KEY) ?: return@firstOrNull false
            info.sessionKey == place.key && info.file.depotPath == place.file.depotPath && e.getUserData(P4DeckDiffInfo.SIDE) == place.side
        }

    /** Selects the editor tab (a diff tab) that contains [editor]. */
    private fun selectTabOf(editor: Editor) {
        val manager = FileEditorManager.getInstance(project)
        val file = manager.allEditors.firstOrNull { SwingUtilities.isDescendingFrom(editor.component, it.component) }?.file ?: return
        if (manager.selectedFiles.none { it == file }) manager.openFile(file, true)
    }

    private fun moveTo(editor: Editor, offset: Int) {
        editor.caretModel.moveToOffset(offset.coerceIn(0, editor.document.textLength))
        editor.scrollingModel.scrollToCaret(ScrollType.CENTER)
        editor.contentComponent.requestFocusInWindow()
    }

    /** Reuses an open diff tab of this changelist; returns false when a new one must be opened. */
    fun reuse(details: ChangeDetails, selected: ChangeFile?, line: Int?, side: Side = Side.RIGHT): Boolean {
        val key = P4DeckDiffInfo(details, selected ?: details.files.firstOrNull() ?: return false).sessionKey
        val session = sessions[key] ?: return false
        val manager = FileEditorManager.getInstance(project)
        if (!manager.isFileOpen(session.file) || session.details.files.map { it.depotPath } != details.files.map { it.depotPath }) {
            sessions.remove(key)
            return false
        }
        manager.openFile(session.file, true)
        val processor = manager.getEditors(session.file).firstNotNullOfOrNull {
            (it as? DiffEditorViewerFileEditor)?.editorViewer as? CacheDiffRequestChainProcessor
        } ?: return true
        val target = selected ?: return true
        val index = session.details.files.indexOfFirst { it.depotPath == target.depotPath }
        if (index < 0) return true
        val current = shown[key]
        val viewer = current?.viewer?.get()?.takeUnless { v -> sideEditors(v).values.any { it.isDisposed } }
        if (current?.depotPath == target.depotPath && viewer != null) {
            line?.let { scrollViewer(viewer, it - 1, side) }
        } else {
            line?.let { pendingScroll[key to target.depotPath] = side to it - 1 }
            processor.setCurrentRequest(index)
        }
        return true
    }

    fun register(details: ChangeDetails, file: ChainDiffVirtualFile, localPaths: Map<String, String>) {
        val key = P4DeckDiffInfo(details, details.files.firstOrNull() ?: return).sessionKey
        sessions[key] = Session(details, file, localPaths)
    }

    /** Called by [P4DeckDiffExtension] for every viewer of a P4Deck diff request. */
    fun viewerCreated(info: P4DeckDiffInfo, viewer: FrameDiffTool.DiffViewer, request: DiffRequest) {
        val editors = sideEditors(viewer)
        if (editors.isEmpty()) return
        shown[info.sessionKey] = Shown(WeakReference(viewer), info.file.depotPath)
        pendingPlace.remove(info.sessionKey to info.file.depotPath)?.let { place ->
            val editor = editors[place.side] ?: editors.values.first()
            val document = editor.document
            val line = document.getLineNumber(place.offset.coerceIn(0, document.textLength))
            request.putUserData(DiffUserDataKeys.SCROLL_TO_LINE, Pair.create(place.side, line))
            ApplicationManager.getApplication().invokeLater { if (!editor.isDisposed) moveTo(editor, place.offset) }
        }
        pendingScroll.remove(info.sessionKey to info.file.depotPath)?.let { (side, line) ->
            request.putUserData(DiffUserDataKeys.SCROLL_TO_LINE, Pair.create(side, line))
            ApplicationManager.getApplication().invokeLater { scrollViewer(viewer, line, side) }
        }
        for ((side, editor) in editors) {
            editor.putUserData(P4DeckDiffInfo.KEY, info)
            editor.putUserData(P4DeckDiffInfo.SIDE, side)
            // A plain AWT listener: the editor's own Ctrl+Click handling consumes the editor mouse
            // event, so editor mouse listeners added later never see the click.
            val clicks = object : MouseAdapter() {
                override fun mousePressed(e: MouseEvent) {
                    if (e.isControlDown || e.isMetaDown || e.button == MouseEvent.BUTTON2) {
                        markIntent(info, editor, editor.logicalPositionToOffset(editor.xyToLogicalPosition(e.point)))
                    }
                }
            }
            editor.contentComponent.addMouseListener(clicks)
            editor.caretModel.addCaretListener(object : CaretListener {
                override fun caretPositionChanged(event: CaretEvent) = onCaretMoved(event.editor)
            }, viewer)
            Disposer.register(viewer) { editor.contentComponent.removeMouseListener(clicks) }
        }
    }

    private fun scrollViewer(viewer: FrameDiffTool.DiffViewer, line: Int, side: Side = Side.RIGHT) {
        val editors = sideEditors(viewer)
        val editor = editors[side]?.takeIf { it.document.textLength > 0 } ?: editors[side.other()] ?: editors[side] ?: return
        if (editor.isDisposed) return
        scrollTo(editor, line)
        editor.contentComponent.requestFocusInWindow()
    }

    private fun onSelectionChanged(event: FileEditorManagerEvent) {
        // Another tab got selected right after a jump started: the jump happened.
        if (event.newFile != null && event.newFile != event.oldFile) commitJump()
        val current = intent ?: return
        val file = event.newFile ?: return
        if (System.currentTimeMillis() - current.time > INTENT_MILLIS) return
        if (file is ChainDiffVirtualFile) return
        val follow = P4DeckSettings.getInstance().state.followNavigationIntoDiff
        val session = sessions[current.info.sessionKey]?.takeIf { follow }
        val path = file.path.replace('\\', '/')
        val target = session?.details?.files?.firstOrNull { f ->
            file.isInLocalFileSystem && session.localPaths[f.depotPath]?.replace('\\', '/')?.equals(path, ignoreCase = true) == true
        }
        if (session == null || target == null) {
            // The jump left the changelist: Back from that editor returns to the diff.
            intent = null
            backSteps.lastOrNull()?.landedFile = file
            return
        }
        intent = null
        val justOpened = (openedAt[file] ?: 0) >= current.time
        followIntoDiff(file, session.details, target, justOpened, CARET_TRIES)
    }

    /**
     * Replaces the editor a jump opened with the changelist diff at the same line. The navigation
     * sets the caret after the editor is selected, and Rider's own navigation does it later still,
     * so a caret still at the start of a newly opened file is read again a few times.
     */
    private fun followIntoDiff(file: VirtualFile, details: ChangeDetails, target: ChangeFile, justOpened: Boolean, tries: Int) {
        alarm.addRequest({
            val editor: Editor? = (FileEditorManager.getInstance(project).getSelectedEditor(file) as? TextEditor)?.editor
            if (justOpened && tries > 0 && editor != null && editor.caretModel.offset == 0) {
                followIntoDiff(file, details, target, justOpened, tries - 1)
                return@addRequest
            }
            val line = editor?.caretModel?.logicalPosition?.line ?: 0
            if (justOpened) FileEditorManager.getInstance(project).closeFile(file)
            if (!reuse(details, target, line + 1)) ChangeDiffs.show(project, details, target, line + 1)
        }, 100)
    }

    override fun dispose() {}

    companion object {
        private const val INTENT_MILLIS = 3000L
        private const val MAX_STEPS = 50
        /** Extra 100 ms reads of the caret after a jump into a newly opened file. */
        private const val CARET_TRIES = 15
        private val NAVIGATION_WORDS = listOf("Goto", "GoTo", "Navigat", "Declaration", "Implementation", "Usages")

        fun getInstance(project: Project): DiffSessions = project.service()
    }
}

/** Adds the sticky scope header and navigation tracking to P4Deck diff viewers. */
class P4DeckDiffExtension : DiffExtension() {
    override fun onViewerCreated(viewer: FrameDiffTool.DiffViewer, context: DiffContext, request: DiffRequest) {
        val info = request.getUserData(P4DeckDiffInfo.KEY) ?: return
        val project = context.project ?: return
        val editors = sideEditors(viewer).values.toList()
        if (editors.isEmpty()) return
        if (!info.isPreview) DiffSessions.getInstance(project).viewerCreated(info, viewer, request)
        val settings = P4DeckSettings.getInstance().state
        if (ScopeScanner.supports(info.file.fileName)) {
            // Rider's own symbol colors reach the workspace side of a pending change once Rider has
            // analyzed the file; until then, and on the base revision, the colors are guessed.
            DiffSymbolHighlighter.install(editors, editors, viewer, settings.diffSymbolColors, settings.diffCaretOccurrences)
        }
        if (settings.stickyScopes && ScopeScanner.supports(info.file.fileName)) {
            for (editor in editors) StickyScopeOverlay.install(editor, viewer)
        }
    }
}

/**
 * The editors of a text diff viewer by the side they show: both for side by side, one for the
 * one-sided viewer the IDE uses when a side is empty (an added or deleted file), none otherwise.
 */
internal fun sideEditors(viewer: FrameDiffTool.DiffViewer): Map<Side, EditorEx> = when (viewer) {
    is TwosideTextDiffViewer -> Side.entries.associateWith { viewer.getEditor(it) }
    is OnesideTextDiffViewer -> viewer.editors.firstOrNull()?.let { mapOf(viewer.side to it) }.orEmpty()
    else -> emptyMap()
}
