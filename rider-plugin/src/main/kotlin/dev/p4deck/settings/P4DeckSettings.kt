package dev.p4deck.settings

import com.intellij.openapi.components.BaseState
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.SimplePersistentStateComponent
import com.intellij.openapi.components.State
import com.intellij.openapi.components.Storage
import com.intellij.openapi.components.service

class P4DeckState : BaseState() {
    /** `p4` executable; empty means `p4` on PATH. */
    var p4Executable by string("")
    /** Directory p4 runs in (P4CONFIG lookup starts here); empty means the project directory. */
    var workDir by string("")
    var pollSeconds by property(3)
    var historyLimit by property(200)
    var historyMineOnly by property(false)
    /** Ctrl+B / Ctrl+Click from a changelist diff into another file of the change opens that file's diff. */
    var followNavigationIntoDiff by property(true)
    /** Pinned header with the enclosing class / function / block above each side of a diff. */
    var stickyScopes by property(true)
    /** Colors for macros, types, functions and members in diffs, guessed from naming and syntax. */
    var diffSymbolColors by property(true)
    /** Marks every occurrence of the identifier under the caret on both sides of a diff. */
    var diffCaretOccurrences by property(true)
    /** Shows an embedded diff preview pane on the right side of the tool window when selecting a file. */
    var showDiffPreview by property(true)
    /** Double-clicking a file in the change tree opens the local source file instead of a diff tab. */
    var doubleClickOpensSource by property(true)
}

@Service(Service.Level.APP)
@State(name = "P4DeckSettings", storages = [Storage("p4deck.xml")])
class P4DeckSettings : SimplePersistentStateComponent<P4DeckState>(P4DeckState()) {
    companion object {
        fun getInstance(): P4DeckSettings = service()
    }
}
