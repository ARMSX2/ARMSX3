package com.armsx2.ui.xmb

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.armsx2.GameInfo
import java.io.File

/**
 * What the XMB shows, independent of where it is shown (the library in XMB mode, or the in-game
 * menu): columns of items, the way the console lays them out, and the state of moving through them.
 * [XmbView] draws it and feeds it touch; [XmbInput] feeds it the pad.
 */

/**
 * An icon: a firmware image when the firmware has it ([rco]/[name]), drawn over a soft shadow of
 * itself unless [shadow] is off; else [bitmap], a file or a Coil model, else [glyph].
 */
class XmbIcon(
    val rco: String? = null,
    val name: String? = null,
    val glyph: String = "",
    val file: File? = null,
    val model: Any? = null,
    val bitmap: androidx.compose.ui.graphics.ImageBitmap? = null,
    val shadow: Boolean = true,
    /** A second picture in the corner: the cover of the game a friend is playing, say. */
    val inset: Any? = null,
    /** A picture read when the icon is drawn, for one that arrives later (an avatar being decoded). */
    val picture: (() -> androidx.compose.ui.graphics.ImageBitmap?)? = null,
)

/** A pick in an options panel (Triangle) or a choice in a setting. */
class XmbOption(val title: String, val action: () -> Unit)

/** How a setting is changed. */
sealed class XmbEditor {
    class Toggle(val get: () -> Boolean, val set: (Boolean) -> Unit) : XmbEditor()

    class Choice(val labels: List<String>, val get: () -> Int, val set: (Int) -> Unit) : XmbEditor() {
        /** A colour beside each choice, as Theme Settings > Color shows its colours. */
        var swatches: List<androidx.compose.ui.graphics.Color>? = null
    }

    /** Typed on the pad keyboard. [set] is given what was typed, when it is not what was there. */
    class Text(val get: () -> String, val set: (String) -> Unit) : XmbEditor()

    /** A number. [step] is what the bar snaps to under a finger; a press moves it by one. */
    class Range(
        val min: Float,
        val max: Float,
        val step: Float,
        val get: () -> Float,
        val set: (Float) -> Unit,
        val format: (Float) -> String,
    ) : XmbEditor() {
        private val fine = 1f

        /** The step once a direction has been held: a round number, about a fortieth of the range. */
        val fast: Float = run {
            val wanted = (max - min) / 40f
            var unit = 1f
            var found = fine
            while (found < wanted) {
                found = listOf(1f, 2f, 5f, 10f).map { it * unit }.firstOrNull { it >= wanted } ?: found
                unit *= 10f
            }
            maxOf(found, fine)
        }

        /** [value] one press on in [dir] (-1 or 1). [held] goes by [fast], landing on its multiples. */
        fun next(value: Float, dir: Int, held: Boolean): Float {
            val to = when {
                !held || fast <= fine -> value + dir * fine
                dir > 0 -> (kotlin.math.floor(value / fast) + 1f) * fast
                else -> (kotlin.math.ceil(value / fast) - 1f) * fast
            }
            // Past what a Float counts by ones, a fine step would not move it.
            return (if (to == value) value + dir * maxOf(step, fast) else to).coerceIn(min, max)
        }
    }
}

sealed class XmbNode(val key: String, val title: String, val icon: XmbIcon) {
    /** Second line under the title (or, for a setting, its current value). */
    open val subtitle: String? get() = null

    class Action(
        key: String,
        title: String,
        icon: XmbIcon,
        private val sub: String? = null,
        val options: List<XmbOption> = emptyList(),
        /** A level shown as a bar under the focused item, 0..1: a microphone's, say. */
        val meter: (() -> Float)? = null,
        val onConfirm: () -> Unit,
    ) : XmbNode(key, title, icon) {
        override val subtitle: String? get() = sub
    }

    /**
     * Opens a list of its own, beside the item, as the console's settings do. A [live] list is
     * read again as it is drawn, so it follows what it shows (a settings tab's rows appearing and
     * going as they are set); [host] is composed out of sight while the list is open, for the
     * settings tab whose rows the list shows (see [XmbCollector]).
     */
    class Folder(
        key: String,
        title: String,
        icon: XmbIcon,
        private val sub: String? = null,
        val live: Boolean = false,
        val host: (@Composable () -> Unit)? = null,
        /**
         * Drawn beside the list while it (or a list inside it) is open, as the console shows a
         * preview: given the keys of the focused item and of the open lists, innermost first.
         */
        val aside: (@Composable (keys: List<String>) -> Unit)? = null,
        /** What Triangle offers on it (an album's Change Cover). */
        val options: List<XmbOption> = emptyList(),
        val children: () -> List<XmbNode>,
    ) : XmbNode(key, title, icon) {
        override val subtitle: String? get() = sub
    }

    /**
     * Opens a full panel over the XMB, for a screen with more to it than a list. A [fullscreen]
     * one (the video player) has the whole screen, black, with no title row.
     */
    class Panel(
        key: String,
        title: String,
        icon: XmbIcon,
        private val sub: String? = null,
        val fullscreen: Boolean = false,
        val content: @Composable (close: () -> Unit) -> Unit,
    ) : XmbNode(key, title, icon) {
        override val subtitle: String? get() = sub
    }

    class Setting(
        key: String,
        title: String,
        icon: XmbIcon,
        val editor: XmbEditor,
        val value: () -> String,
        val description: String? = null,
        val changed: () -> Boolean = { false },
        /** What Triangle offers on it, beside changing it. */
        val options: List<XmbOption> = emptyList(),
    ) : XmbNode(key, title, icon) {
        override val subtitle: String? get() = value()
    }

    class Game(
        val game: GameInfo,
        title: String,
        icon: XmbIcon,
        private val sub: String?,
        val onLaunch: () -> Unit,
        val onOptions: () -> Unit,
        val onSettings: () -> Unit,
        /** Where the game's own XMB media (PIC1, SND0, ICON1) is, when it has a folder. */
        val mediaDir: File? = null,
    ) : XmbNode(game.uri.toString(), title, icon) {
        override val subtitle: String? get() = sub
    }
}

/** The same item under another icon. */
internal fun XmbNode.withIcon(icon: XmbIcon): XmbNode = when (this) {
    is XmbNode.Action -> XmbNode.Action(key, title, icon, subtitle, options, meter, onConfirm)
    is XmbNode.Folder -> XmbNode.Folder(key, title, icon, subtitle, live, host, aside, options, children)
    is XmbNode.Panel -> XmbNode.Panel(key, title, icon, subtitle, fullscreen, content)
    is XmbNode.Setting -> XmbNode.Setting(key, title, icon, editor, value, description, changed, options)
    is XmbNode.Game -> this
}

class XmbColumn(
    val key: String,
    val title: String,
    val icon: XmbIcon,
    val items: List<XmbNode>,
    /** The item focused on first visit. */
    val defaultFocus: Int = 0,
)

/**
 * Where the XMB is: which column, which item in each, what sub-lists are open, and the editor,
 * options panel or full panel on top. Everything here is snapshot state, so [XmbView] redraws on
 * any change and the pad, touch and code can all drive it.
 */
class XmbController(initialColumn: String? = null, initialFocus: Map<String, Int> = emptyMap()) {
    /**
     * An open list. It keeps the folder it was opened from only until the columns are built again:
     * reading [children] first finds the folder anew by its key, so a list follows what it shows
     * (a download's progress, a list that has just arrived, hosting that has just started) without
     * being closed and opened again.
     */
    class Level(node: XmbNode, children: List<XmbNode>, focus: Int, live: (() -> List<XmbNode>)? = null) {
        var node: XmbNode = node
            private set
        private var fixed = children
        private var live = live
        internal var owner: XmbController? = null
        val children: List<XmbNode>
            get() {
                owner?.refresh(this)
                return own
            }
        internal val own: List<XmbNode> get() = live?.invoke() ?: fixed
        var focus by mutableIntStateOf(focus)

        internal fun adopt(fresh: XmbNode) {
            if (fresh === node) return
            // A list with a hidden host is filled by that host, which stays the one composed for
            // this list: a fresh copy of the folder may be reading another collector, never filled.
            if ((node as? XmbNode.Folder)?.host != null) return
            node = fresh
            if (fresh is XmbNode.Folder) {
                if (fresh.live) live = fresh.children else { live = null; fixed = fresh.children() }
            }
        }
    }

    /** Point [level] and the lists above it at the folders as the columns have them now. */
    internal fun refresh(level: Level) {
        val depth = levels.indexOf(level)
        if (depth < 0) return
        var list: List<XmbNode> = currentColumn()?.items ?: return
        for (i in 0..depth) {
            val l = levels[i]
            val fresh = list.firstOrNull { it.key == l.node.key } ?: return
            l.adopt(fresh)
            if (i < depth) list = l.own
        }
    }

    class Editing(val node: XmbNode.Setting, choice: Int, value: Float) {
        var choice by mutableIntStateOf(choice)
        var value by mutableFloatStateOf(value)
    }

    class Options(val title: String, val options: List<XmbOption>) {
        var focus by mutableIntStateOf(0)
    }

    /**
     * A question in the console's dialog: [message] over [buttons] side by side (Yes, No).
     * [onDismiss] runs when it is backed out of with no button chosen.
     */
    class Dialog(val message: String, val buttons: List<XmbOption>, focus: Int = 0, val onDismiss: (() -> Unit)? = null) {
        var focus by mutableIntStateOf(focus)
    }

    /** Set by the view each frame: the columns as they are now. */
    internal var columns: List<XmbColumn> = emptyList()

    private var wantedColumn: String? = initialColumn
    var column by mutableIntStateOf(0)
    val focus = mutableStateMapOf<String, Int>().apply { putAll(initialFocus) }
    val levels = mutableStateListOf<Level>()
    var editing by mutableStateOf<Editing?>(null)
    var options by mutableStateOf<Options?>(null)
    var panel by mutableStateOf<XmbNode.Panel?>(null)
    var dialog by mutableStateOf<Dialog?>(null)

    /** Set by an open panel with a layer of its own: Circle goes to it first; true when it took it. */
    var panelBack: (() -> Boolean)? = null

    /** Circle with nothing open: the library ignores it, the in-game menu closes. */
    var onBackAtRoot: () -> Unit = {}

    // The item the cursor is on in each column, by key, and the column's items as they were: when
    // an item appears or goes above it (Now Playing heading the Music column, a friend coming
    // online), the cursor stays on that item rather than on the place it was. Only a change in
    // the items moves it; the cursor moving is the user's.
    private val focusedKeys = HashMap<String, String>()
    private val shownItems = HashMap<String, List<XmbNode>>()

    internal fun attach(columns: List<XmbColumn>) {
        this.columns = columns
        wantedColumn?.let { key ->
            columns.indexOfFirst { it.key == key }.takeIf { it >= 0 }?.let { column = it }
            wantedColumn = null
        }
        if (columns.isNotEmpty() && column > columns.lastIndex) column = columns.lastIndex
        for (c in columns) {
            val before = shownItems.put(c.key, c.items)
            val at = focus[c.key] ?: continue
            val was = focusedKeys[c.key]
            if (before != null && before !== c.items && was != null && c.items.getOrNull(at)?.key != was &&
                before.map { it.key } != c.items.map { it.key }
            ) {
                val moved = c.items.indexOfFirst { it.key == was }
                if (moved >= 0) focus[c.key] = moved
            }
            c.items.getOrNull(focus[c.key] ?: at)?.let { focusedKeys[c.key] = it.key }
        }
    }

    fun currentColumn(): XmbColumn? = columns.getOrNull(column)

    fun focusOf(c: XmbColumn): Int =
        (focus[c.key] ?: c.defaultFocus).coerceIn(0, (c.items.size - 1).coerceAtLeast(0))

    /** The item the cursor is on at the top level of the current column. */
    fun rootNode(): XmbNode? = currentColumn()?.let { it.items.getOrNull(focusOf(it)) }

    /** The item the cursor is on, at whatever depth. */
    fun focusedNode(): XmbNode? {
        val level = levels.lastOrNull() ?: return rootNode()
        val children = level.children
        return children.getOrNull(level.focus.coerceAtMost(children.lastIndex))
    }

    val busy: Boolean get() = editing != null || options != null || panel != null || dialog != null

    /** Ask [message] with [yes] and [no], as the console asks before turning off or quitting. */
    fun ask(message: String, yes: String, no: String, focusNo: Boolean = false, onYes: () -> Unit) {
        XmbSounds.play(XmbSounds.Sfx.OPTION)
        dialog = Dialog(message, listOf(XmbOption(yes, onYes), XmbOption(no) {}), if (focusNo) 1 else 0)
    }

    /** Tell [message] with a single [ok]: with the error sound, or the system's OK one for news that is good. */
    fun tell(message: String, ok: String, error: Boolean = true) {
        XmbSounds.play(if (error) XmbSounds.Sfx.ERROR else XmbSounds.Sfx.SYSTEM_OK)
        dialog = Dialog(message, listOf(XmbOption(ok) {}))
    }

    fun selectColumn(index: Int) {
        if (index == column || index !in columns.indices) return
        closeAll()
        column = index
        XmbSounds.play(XmbSounds.Sfx.CURSOR)
    }

    fun setFocus(index: Int) {
        val level = levels.lastOrNull()
        if (level != null) {
            val i = index.coerceIn(0, (level.children.size - 1).coerceAtLeast(0))
            if (i != level.focus) {
                level.focus = i
                XmbSounds.play(XmbSounds.Sfx.CURSOR)
            }
            return
        }
        val c = currentColumn() ?: return
        val i = index.coerceIn(0, (c.items.size - 1).coerceAtLeast(0))
        if (i != focusOf(c)) {
            focus[c.key] = i
            XmbSounds.play(XmbSounds.Sfx.CURSOR)
        }
    }

    fun move(dx: Int, dy: Int) {
        dialog?.let { d ->
            val step = if (dx != 0) dx else dy
            val next = (d.focus + step).coerceIn(0, (d.buttons.size - 1).coerceAtLeast(0))
            if (next != d.focus) {
                d.focus = next
                XmbSounds.play(XmbSounds.Sfx.CURSOR)
            }
            return
        }
        options?.let { o ->
            if (dy != 0) {
                val next = (o.focus + dy).coerceIn(0, (o.options.size - 1).coerceAtLeast(0))
                if (next != o.focus) {
                    o.focus = next
                    XmbSounds.play(XmbSounds.Sfx.CURSOR)
                }
            }
            return
        }
        editing?.let { e ->
            when (val ed = e.node.editor) {
                is XmbEditor.Range -> {
                    val delta = if (dx != 0) dx else -dy
                    if (delta != 0) {
                        // A held direction arrives as presses close together: count them.
                        val dir = if (delta > 0) 1 else -1
                        val now = android.os.SystemClock.uptimeMillis()
                        rangeRun = if (dir == rangeDir && now - rangeAt < HELD_GAP_MS) rangeRun + 1 else 0
                        rangeDir = dir
                        rangeAt = now
                        nudge(dir, held = rangeRun >= HELD_PRESSES)
                    }
                }
                is XmbEditor.Text -> {}
                is XmbEditor.Choice, is XmbEditor.Toggle -> {
                    val count = if (ed is XmbEditor.Choice) ed.labels.size else 2
                    if (dy != 0) {
                        val next = (e.choice + dy).coerceIn(0, (count - 1).coerceAtLeast(0))
                        if (next != e.choice) {
                            e.choice = next
                            XmbSounds.play(XmbSounds.Sfx.CURSOR)
                        }
                    }
                }
            }
            return
        }
        if (panel != null) return
        if (levels.isNotEmpty()) {
            if (dx < 0) {
                back()
                return
            }
            if (dy != 0) levels.last().let { setFocus(it.focus + dy) }
            return
        }
        if (dx != 0) {
            selectColumn((column + dx).coerceIn(0, (columns.size - 1).coerceAtLeast(0)))
            return
        }
        if (dy != 0) currentColumn()?.let { setFocus(focusOf(it) + dy) }
    }

    private var rangeRun = 0
    private var rangeDir = 0
    private var rangeAt = 0L

    /** Move the number being edited one press in [dir]; false when it is not one, or is at its end. */
    fun nudge(dir: Int, held: Boolean): Boolean {
        val e = editing ?: return false
        val ed = e.node.editor as? XmbEditor.Range ?: return false
        val next = ed.next(e.value, dir, held)
        if (next == e.value) return false
        e.value = next
        ed.set(next)
        XmbSounds.play(XmbSounds.Sfx.CURSOR)
        return true
    }

    fun confirm() {
        dialog?.let { d ->
            val pick = d.buttons.getOrNull(d.focus)
            dialog = null
            XmbSounds.play(XmbSounds.Sfx.DECIDE)
            pick?.action?.invoke()
            return
        }
        options?.let { o ->
            val pick = o.options.getOrNull(o.focus)
            options = null
            XmbSounds.play(XmbSounds.Sfx.DECIDE)
            pick?.action?.invoke()
            return
        }
        editing?.let { e ->
            when (val ed = e.node.editor) {
                is XmbEditor.Toggle -> ed.set(e.choice == 0)
                is XmbEditor.Choice -> ed.set(e.choice)
                is XmbEditor.Range -> ed.set(e.value)
                is XmbEditor.Text -> {}
            }
            editing = null
            XmbSounds.play(XmbSounds.Sfx.DECIDE)
            return
        }
        if (panel != null) return
        open(focusedNode() ?: return)
    }

    /** Act on [node]: what Cross does on it. */
    fun open(node: XmbNode) {
        when (node) {
            is XmbNode.Action -> {
                XmbSounds.play(XmbSounds.Sfx.DECIDE)
                node.onConfirm()
            }
            is XmbNode.Folder -> {
                if (node.live) {
                    // Filled as its tab is composed, a frame from now.
                    XmbSounds.play(XmbSounds.Sfx.DECIDE)
                    levels.add(Level(node, emptyList(), 0, node.children).also { it.owner = this })
                    return
                }
                val children = node.children()
                if (children.isEmpty()) {
                    XmbSounds.play(XmbSounds.Sfx.ERROR)
                    return
                }
                XmbSounds.play(XmbSounds.Sfx.DECIDE)
                levels.add(Level(node, children, 0).also { it.owner = this })
            }
            is XmbNode.Panel -> {
                XmbSounds.play(XmbSounds.Sfx.DECIDE)
                panel = node
            }
            is XmbNode.Setting -> {
                XmbSounds.play(XmbSounds.Sfx.DECIDE)
                editing = when (val ed = node.editor) {
                    // The keyboard takes the pad, not the side panel.
                    is XmbEditor.Text -> {
                        val was = ed.get()
                        XmbKeyboard.ask(node.title, was) { typed -> if (typed != was) ed.set(typed) }
                        null
                    }
                    is XmbEditor.Toggle -> Editing(node, if (ed.get()) 0 else 1, 0f)
                    is XmbEditor.Choice -> Editing(node, ed.get().coerceIn(0, (ed.labels.size - 1).coerceAtLeast(0)), 0f)
                    is XmbEditor.Range -> Editing(node, 0, ed.get())
                }
            }
            is XmbNode.Game -> {
                XmbSounds.play(XmbSounds.Sfx.DECIDE)
                node.onLaunch()
            }
        }
    }

    fun back() {
        when {
            dialog != null -> {
                val d = dialog
                dialog = null
                d?.onDismiss?.invoke()
            }
            options != null -> options = null
            editing != null -> {
                // A range applies as it moves, so backing out keeps where it was left; a list
                // applies only on Cross, so backing out is a cancel.
                editing = null
            }
            // A panel with something of its own open (the video player's options) closes that first.
            panel != null -> if (panelBack?.invoke() != true) panel = null
            levels.isNotEmpty() -> levels.removeAt(levels.lastIndex)
            else -> {
                XmbSounds.play(XmbSounds.Sfx.CANCEL)
                onBackAtRoot()
                return
            }
        }
        XmbSounds.play(XmbSounds.Sfx.CANCEL)
    }

    /** Triangle: the focused item's options. */
    fun openOptions() {
        if (busy) return
        when (val node = focusedNode()) {
            is XmbNode.Game -> {
                XmbSounds.play(XmbSounds.Sfx.OPTION)
                node.onOptions()
            }
            is XmbNode.Action -> if (node.options.isNotEmpty()) {
                XmbSounds.play(XmbSounds.Sfx.OPTION)
                options = Options(node.title, node.options)
            } else {
                XmbSounds.play(XmbSounds.Sfx.ERROR)
            }
            is XmbNode.Setting -> if (node.options.isNotEmpty()) {
                XmbSounds.play(XmbSounds.Sfx.OPTION)
                options = Options(node.title, node.options)
            } else {
                XmbSounds.play(XmbSounds.Sfx.ERROR)
            }
            is XmbNode.Folder -> if (node.options.isNotEmpty()) {
                XmbSounds.play(XmbSounds.Sfx.OPTION)
                options = Options(node.title, node.options)
            } else {
                XmbSounds.play(XmbSounds.Sfx.ERROR)
            }
            else -> XmbSounds.play(XmbSounds.Sfx.ERROR)
        }
    }

    /** Square: the focused game's own settings. */
    fun square() {
        if (busy) return
        (focusedNode() as? XmbNode.Game)?.let {
            XmbSounds.play(XmbSounds.Sfx.DECIDE)
            it.onSettings()
        }
    }

    fun closeAll() {
        dialog?.let { d ->
            dialog = null
            d.onDismiss?.invoke()
        }
        options = null
        editing = null
        panel = null
        levels.clear()
    }
}

/** Presses closer together than this are a direction being held (it repeats every 110 ms or less). */
private const val HELD_GAP_MS = 160L

/** Repeats of a held direction before a number moves by its fast step. */
internal const val HELD_PRESSES = 10

/**
 * The pad's way in. HomeInputController hands every press here while [active], and the in-game
 * menu does the same while it shows the XMB. [blocked] holds input during the boot animation.
 */
object XmbInput {
    @Volatile var controller: XmbController? = null
    /** The registration holding [controller] (see XmbView). */
    @Volatile var owner: Any? = null
    @Volatile var blocked = false

    /** While [blocked] by the boot animation, Cross or Circle skips it. */
    @Volatile var skip: (() -> Unit)? = null

    fun active(): Boolean = controller != null

    fun move(dx: Int, dy: Int): Boolean {
        val c = controller ?: return false
        if (!blocked) c.move(dx, dy)
        return true
    }

    fun confirm(): Boolean {
        val c = controller ?: return false
        if (blocked) skip?.invoke() else c.confirm()
        return true
    }

    fun back(): Boolean {
        val c = controller ?: return false
        if (blocked) skip?.invoke() else c.back()
        return true
    }

    fun options(): Boolean {
        val c = controller ?: return false
        if (!blocked) c.openOptions()
        return true
    }

    fun square(): Boolean {
        val c = controller ?: return false
        if (!blocked) c.square()
        return true
    }

    /** L1 / R1: a page of items at a time. */
    fun page(dir: Int): Boolean {
        val c = controller ?: return false
        if (!blocked && !c.busy) repeat(5) { c.move(0, dir) }
        return true
    }
}

/**
 * L1, R1 and Square for a panel that has a use for them: the music player's previous and next song
 * and its visualizer, the video player's previous and next video. A panel takes the pad through the
 * settings registry (as every app screen in a panel does), which has no use for those buttons.
 * MainActivityRuntime hands them here while a panel is open; [handler] is set by the panel while it
 * shows and says whether it used the press.
 */
object XmbPanelKeys {
    enum class Key { L1, R1, Square }

    @Volatile var handler: ((Key) -> Boolean)? = null

    /** An Android key code; true when the panel used it. */
    fun press(keyCode: Int): Boolean {
        val key = when (keyCode) {
            android.view.KeyEvent.KEYCODE_BUTTON_L1 -> Key.L1
            android.view.KeyEvent.KEYCODE_BUTTON_R1 -> Key.R1
            android.view.KeyEvent.KEYCODE_BUTTON_X -> Key.Square
            else -> return false
        }
        if (XmbInput.controller?.panel == null) return false
        return handler?.invoke(key) ?: false
    }
}

/** While shown, the panel's own use for L1, R1 and Square ([XmbPanelKeys]). */
@Composable
internal fun XmbPanelKeysEffect(handler: (XmbPanelKeys.Key) -> Boolean) {
    val current = androidx.compose.runtime.rememberUpdatedState(handler)
    androidx.compose.runtime.DisposableEffect(Unit) {
        val h: (XmbPanelKeys.Key) -> Boolean = { current.value(it) }
        XmbPanelKeys.handler = h
        onDispose { if (XmbPanelKeys.handler === h) XmbPanelKeys.handler = null }
    }
}

/**
 * Questions asked from inside the XMB, put in the XMB's own dialog. A settings tab composed for
 * an XMB list (XmbCollector) asks its questions this way, as does an app-wide prompt raised from
 * the XMB (GlobalConfirm), so the question is seen and answered in the XMB and nothing out of sight
 * takes the pad.
 */
object XmbDialogs {
    /** The XMB on screen now, at home or over a game, when nothing of the app's is open over it. */
    fun target(): XmbController? {
        if (!XmbMode.active.value) return null
        val c = if (com.armsx2.ui.WindowImpl.overlayVisible.value) {
            if (XmbInGame.takesPad()) XmbInGame.controller else null
        } else {
            XmbInput.controller
        }
        return c?.takeIf { it.panel == null }
    }

    /** Ask [title] / [message] with [confirmLabel] and [dismissLabel] (focused, the safe one). */
    fun ask(
        c: XmbController,
        title: String,
        message: String,
        confirmLabel: String,
        dismissLabel: String,
        onConfirm: () -> Unit,
        onDismiss: () -> Unit,
        alternative: Pair<String, () -> Unit>? = null,
    ) {
        val answers = listOfNotNull(
            XmbOption(confirmLabel, onConfirm),
            alternative?.let { (label, onPick) -> XmbOption(label, onPick) },
            XmbOption(dismissLabel, onDismiss),
        )
        c.dialog = XmbController.Dialog(
            listOf(title, message).filter { it.isNotBlank() }.joinToString("\n"),
            answers,
            focus = answers.lastIndex,
            onDismiss = onDismiss,
        )
        XmbSounds.play(XmbSounds.Sfx.OPTION)
    }
}
