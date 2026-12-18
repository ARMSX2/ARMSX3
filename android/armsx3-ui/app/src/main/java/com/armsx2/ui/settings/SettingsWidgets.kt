package com.armsx2.ui.settings

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import com.armsx2.ui.common.AlertDialog
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.nativeKeyCode
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerId
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.armsx2.ui.settings.SettingsControllerNav.move
import com.armsx2.i18n.str
import kotlin.math.abs
import kotlin.math.roundToInt
import android.view.KeyEvent as AndroidKeyEvent
import androidx.core.content.edit

/**
 * Shared widget primitives for the in-game settings tabs. Style matches
 * InGameOverlay's MenuRow — left-anchored alpha aura on the row bg,
 * white text, transparent borders. Each row is 24dp tall to keep the
 * tab content fitting in the same 75% screen height the Playing-Now
 * tab uses.
 */

private val focusBlue = Color(0xFF3DA5FF)

val LocalSettingsScrollState = staticCompositionLocalOf<ScrollState?> { null }

@Composable
fun settingsScrollState(): ScrollState = LocalSettingsScrollState.current ?: remember { ScrollState(0) }

/** Horizontal background gradient that matches the divider direction. */
@Composable
internal fun rowAura() = Brush.horizontalGradient(
    listOf(MaterialTheme.colorScheme.onSurface.copy(alpha = 0.055f), Color.Transparent),
)

/** The nav layer the controls composed here belong to, for those that don't name one. An overlay
 *  provides its layer once (the in-game menu's Friends panel does) and everything inside it, shared
 *  rows included, registers under that layer with no plumbing. */
internal val LocalNavLayer = staticCompositionLocalOf<String?> { null }

internal object SettingsControllerNav {
    private data class Item(
        val id: String,
        val onConfirm: (() -> Unit)?,
        val onLeft: (() -> Unit)?,
        val onRight: (() -> Unit)?,
        val layer: String? = null,
        val onSecondary: (() -> Unit)? = null,
    )

    // Exclusive input layer. When non-null (e.g. the nav drawer is open), only
    // items registered with that layer participate in nav — otherwise the drawer
    // selection could "escape" into the still-composed screen behind it.
    val activeLayer = mutableStateOf<String?>(null)

    private fun inActiveLayer(id: String): Boolean =
        registry[id]?.layer == activeLayer.value

    private var scopeKey: String = ""
    // Persistent registry keyed by row id. Each row UPSERTS its latest closures
    // on every composition (via SideEffect in controllerFocusable) and removes
    // itself on dispose. This is the fix for adjust skipping / getting stuck:
    // the old begin/register/end list assumed every row re-registers on every
    // recomposition, but when you change ONE value only that row recomposes —
    // RootTabs (which calls begin/end) does not — so the list kept a STALE
    // closure capturing the old index, and the next press either no-op'd
    // ("stuck") or double-stepped ("skip"). A registry keyed by id always holds
    // the freshest closure regardless of which rows recomposed.
    private val registry = LinkedHashMap<String, Item>()
    // On-screen position (y, x) per id, fed by controllerFocusable's
    // onGloballyPositioned. Nav order follows this (top→bottom, left→right) so it
    // matches what the user sees even when a section appears later than others
    // (e.g. the memcard "New Card" form, which registers after the card list but
    // is drawn above it).
    private val positions = HashMap<String, Pair<Float, Float>>()
    private val selectedId = mutableStateOf<String?>(null)
    val selectedIndex = mutableIntStateOf(-1)
    val scrollVelocity = mutableFloatStateOf(0f)

    /** The id of the currently highlighted control (null if none). Screens read
     *  this to react to WHICH control is focused — e.g. the settings hub snaps its
     *  scroll to the very top when a category chip regains focus. */
    fun currentSelectedId(): String? = selectedId.value

    // Each control's layout, read again before a spatial move. A lazy grid's scroll moves its
    // cells without telling onGloballyPositioned, so a position kept from that callback could be
    // a row behind: in the avatar picker the selected cell and the row below it then sat at the
    // same height, and Down found nothing to go to.
    private val coordinates = HashMap<String, LayoutCoordinates>()

    fun setPosition(id: String, layout: LayoutCoordinates) {
        coordinates[id] = layout
        val p = layout.positionInRoot()
        positions[id] = p.y to p.x
    }

    private fun refreshPositions() {
        for ((id, layout) in coordinates) {
            if (!layout.isAttached) continue
            val p = layout.positionInRoot()
            positions[id] = p.y to p.x
        }
    }

    private fun orderedIds(): List<String> {
        // Sort by measured y (then x). Items that haven't reported a position YET — an
        // off-screen row before its first layout, or a freshly-shown one — INHERIT the
        // previous registered item's y instead of sinking to Float.MAX_VALUE at the bottom.
        // Registration order (LinkedHashMap) mirrors visual order, so an unmeasured row stays
        // navigable in place. Without this, Down from a measured row skipped every unmeasured
        // neighbour and jumped to the next measured item (e.g. past a long driver list to the
        // next dropdown header). A stable insertion-order tiebreak keeps same-y rows in order.
        var lastY = 0f
        val effY = HashMap<String, Float>(registry.size)
        val idx = HashMap<String, Int>(registry.size)
        var i = 0
        val layerIds = registry.keys.filter { inActiveLayer(it) }
        for (id in layerIds) {
            positions[id]?.first?.let { lastY = it }
            effY[id] = lastY
            idx[id] = i++
        }
        return layerIds.sortedWith(
            compareBy(
                { effY[it] ?: 0f },
                { positions[it]?.second ?: 0f },
                { idx[it] ?: 0 },
            ),
        )
    }

    fun begin(scope: String) {
        if (scopeKey != scope) {
            // Switched tab: drop the old selection. The new tab's rows register
            // during this composition and stale ids are pruned by onDispose.
            scopeKey = scope
            selectedId.value = null
            selectedIndex.intValue = -1
        }
    }

    fun register(
        id: String,
        onConfirm: (() -> Unit)? = null,
        onLeft: (() -> Unit)? = null,
        onRight: (() -> Unit)? = null,
        layer: String? = null,
        onSecondary: (() -> Unit)? = null,
    ) {
        // Upsert — replacing an existing key keeps its insertion order (stable
        // visual order) while refreshing the closures to the current value.
        registry[id] = Item(id, onConfirm, onLeft, onRight, layer, onSecondary)
        if (selectedId.value == id)
            selectedIndex.intValue = orderedIds().indexOf(id)
        lateFocus?.let { late ->
            when {
                // The pad has moved since, or another layer is on top: that selection stands
                late.layer != activeLayer.value || selectedId.value != late.fallback -> lateFocus = null
                id == late.id && layer == late.layer -> {
                    lateFocus = null
                    selectById(id)
                }
            }
        }
    }

    /** A control to select once it registers, for a screen whose controls compose a frame after it asks: the
     *  in-game menu reopening on the control it was left on (MenuPlace). [fallback] is what was selected when
     *  it was asked for; if the pad has moved off it by then, that selection stands. */
    private class LateFocus(val layer: String?, val id: String, val fallback: String?)
    private var lateFocus: LateFocus? = null

    /** Select [id] in [layer] (null for the base screen) as soon as it registers, unless the pad moves first. */
    fun focusWhenRegistered(layer: String?, id: String) {
        lateFocus = LateFocus(layer, id, selectedId.value)
    }

    fun unregister(id: String) {
        registry.remove(id)
        positions.remove(id)
        coordinates.remove(id)
        // Handing the selection to the first control scrolls the page there. With the pad driving
        // that keeps it somewhere reachable; under touch it only flung the page to the top when a
        // tapped row went away (Keep on an RPCN friend), so the selection is dropped instead.
        if (selectedId.value == id)
            selectedId.value = if (com.armsx2.ui.common.PadInput.active.value) orderedIds().firstOrNull() else null
        selectedIndex.intValue = orderedIds().indexOf(selectedId.value)
    }

    fun end() {
        // Keep the highlighted index in sync with the current order.
        selectedIndex.intValue = orderedIds().indexOf(selectedId.value)
    }

    fun clearSelection() {
        selectedId.value = null
        selectedIndex.intValue = -1
        scrollVelocity.floatValue = 0f
    }

    fun hasItems(): Boolean = registry.keys.any { inActiveLayer(it) }

    /** Highlight + scroll to the row whose id derives from [label] — used by settings search
     *  to jump to a specific control after switching tabs. The shared row widgets register
     *  label-based ids (toggle:/segmented:/segmented-grid:/slider:<label>[:hash]); sliders
     *  append a composition hash, so those are matched by prefix. Returns true once a row
     *  matched (the target tab must already be composed — retry until it is). */
    fun selectByLabel(label: String): Boolean {
        val ids = orderedIds()
        val exact = setOf("toggle:$label", "segmented:$label", "segmented-grid:$label", "slider:$label")
        val id = ids.firstOrNull { it in exact }
            ?: ids.firstOrNull { it.startsWith("slider:$label:") }
            ?: return false
        selectedId.value = id
        selectedIndex.intValue = ids.indexOf(id)
        return true
    }

    /** Focus a specific control by id. Returns false when it hasn't registered yet, so a caller
     *  that composes its controls in the same frame can retry.
     *
     *  Exists for modal layers (see ConfirmOverlay). Claiming [activeLayer] is what takes the pad
     *  from the cover grid behind the scrim (MainActivityRuntime checks it before handing the grid
     *  any input); taking a selection as well is what gives the first press a button to land on. */
    fun selectById(id: String): Boolean {
        val ids = orderedIds()
        val index = ids.indexOf(id)
        if (index < 0) return false
        selectedId.value = id
        selectedIndex.intValue = index
        return true
    }

    /** True when a registered item in the active layer is currently highlighted —
     *  i.e. the registry "lane" owns D-pad focus (used by the home screen to split
     *  input between the cover grid and the toolbar/recents lane). */
    fun hasSelection(): Boolean =
        selectedId.value?.let { registry.containsKey(it) && inActiveLayer(it) } == true

    /** Number of registered focusable items in the current scope. Used by the
     *  achievements panel nav to know when Down off the last control above the
     *  list should release focus back to the scrollable list. */
    fun count(): Int = registry.size

    fun move(delta: Int): Boolean {
        refreshPositions()
        val ids = orderedIds()
        if (ids.isEmpty() || delta == 0) return false
        val cur = ids.indexOf(selectedId.value)
        val next = if (cur < 0) {
            if (delta < 0) ids.lastIndex else 0
        } else {
            (cur + delta).coerceIn(0, ids.lastIndex)
        }
        selectedId.value = ids[next]
        selectedIndex.intValue = next
        if (next != cur) com.armsx2.MenuSfx.play(com.armsx2.MenuSfx.Event.NAV)
        return true
    }

    /** 2D spatial navigation using captured on-screen positions: move to the
     *  nearest focusable in the (dx, dy) direction. Used by the memory-card dialog
     *  so Left/Right move between a card's Slot 1 / Slot 2 buttons and Up/Down move
     *  between rows — the 1D [move] made the 2-button card rows feel stuck on Slot 1
     *  (any direction just stepped the flat list). Falls back to [move] when nothing
     *  is selected yet. positions[id] = (y, x). */
    fun moveSpatial(dx: Int, dy: Int): Boolean {
        if (dx == 0 && dy == 0) return false
        refreshPositions()
        val curId = selectedId.value
        // Only the active layer takes part, as in [move]. Without this an overlay's rows reached
        // the screen behind them: Up through the capture picker in Settings, Advanced landed on the
        // Frame dump row it covers, which sits between two of its rows on screen.
        val cur = curId?.takeIf { inActiveLayer(it) }?.let { positions[it] }
        if (cur == null) {
            val moved = move(if (dx < 0 || dy < 0) -1 else 1)
            android.util.Log.d("ARMSX2_MCNAV", "moveSpatial dx=$dx dy=$dy cur=$curId NO_POS -> fallback move=$moved")
            return moved
        }
        val cy = cur.first
        val cx = cur.second
        val rowTol = 28f // px; items within this |dy| count as the same visual row

        val target: String? = if (dy != 0) {
            // Vertical: step exactly ONE row in the travel direction, then land on the
            // item in that row whose x is closest to the current x. Row-based (not a
            // per-item distance score) so Up and Down are symmetric and can never skip
            // a row or pick a far diagonal item — the old score could make Up land
            // nowhere useful on the card grid.
            var rowY: Float? = null
            for ((id, p) in positions) {
                if (id == curId || registry[id] == null || !inActiveLayer(id)) continue
                val py = p.first
                if (dy < 0 && py >= cy - rowTol) continue   // need a row strictly above
                if (dy > 0 && py <= cy + rowTol) continue   // need a row strictly below
                rowY = when {
                    rowY == null -> py
                    dy < 0 -> if (py > rowY) py else rowY  // up: highest row still above
                    else -> if (py < rowY) py else rowY    // down: lowest row still below
                }
            }
            val ry = rowY
            if (ry == null) null else {
                var bestId: String? = null
                var bestDx = Float.MAX_VALUE
                for ((id, p) in positions) {
                    if (id == curId || registry[id] == null || !inActiveLayer(id)) continue
                    if (abs(p.first - ry) > rowTol) continue
                    val d = abs(p.second - cx)
                    if (d < bestDx) { bestDx = d; bestId = id }
                }
                bestId
            }
        } else {
            // Horizontal: nearest focusable in the dx direction on (roughly) the same row.
            var bestId: String? = null
            var bestScore = Float.MAX_VALUE
            for ((id, p) in positions) {
                if (id == curId || registry[id] == null || !inActiveLayer(id)) continue
                val ddx = p.second - cx
                val ddy = p.first - cy
                val inDir = if (dx > 0) ddx > 1f && abs(ddy) < rowTol
                            else ddx < -1f && abs(ddy) < rowTol
                if (!inDir) continue
                val score = abs(ddx) + abs(ddy) * 4f
                if (score < bestScore) { bestScore = score; bestId = id }
            }
            bestId
        }

        android.util.Log.d("ARMSX2_MCNAV",
            "moveSpatial dx=$dx dy=$dy cur=$curId curY=$cy curX=$cx n=${positions.size} -> $target")
        if (target == null) return false
        selectedId.value = target
        selectedIndex.intValue = orderedIds().indexOf(target)
        com.armsx2.MenuSfx.play(com.armsx2.MenuSfx.Event.NAV)
        return true
    }

    fun adjust(delta: Int): Boolean {
        if (delta == 0) return false
        val item = selectedItem() ?: return false
        val action = if (delta < 0) item.onLeft else item.onRight
        action ?: return false
        action.invoke()
        return true
    }

    // A setting's full description, per row, for Square: the "i" beside it is touch only.
    private val infos = HashMap<String, Pair<String, String>>()

    fun setInfo(id: String, info: Pair<String, String>?) {
        if (info == null) infos.remove(id) else infos[id] = info
    }

    /** Set by Square; the highlighted row's [InfoHint] opens its panel and clears it. */
    val infoRequest = mutableStateOf<Pair<String, String>?>(null)

    /** Square on a highlighted setting with a description: open that description. */
    fun openInfo(): Boolean {
        val item = selectedItem() ?: return false
        val info = infos[item.id] ?: return false
        infoRequest.value = info
        return true
    }

    fun confirm(): Boolean {
        val item = selectedItem() ?: return false
        val before = com.armsx2.MenuSfx.lastPlayedAt()
        item.onConfirm?.invoke() ?: return false
        // If the invoked action was SILENT (didn't already toggle/navigate/etc.), add a generic
        // select blip. This covers custom controls — RetroAchievements, memory-card, texture-pack,
        // BIOS-location, patches/cheats — that route through the nav registry but aren't one of the
        // self-sounding standard widgets. Anything that made its own sound is left alone (no double).
        if (com.armsx2.MenuSfx.lastPlayedAt() == before) com.armsx2.MenuSfx.play(com.armsx2.MenuSfx.Event.SELECT)
        return true
    }

    /** Triangle on the selected control, for the few with a second action (favouriting an
     *  avatar). False when it has none, so the button keeps whatever else it does there. */
    fun secondary(): Boolean {
        val action = selectedItem()?.onSecondary ?: return false
        action.invoke()
        return true
    }

    fun setScrollVelocity(velocity: Float): Boolean {
        scrollVelocity.floatValue = if (abs(velocity) > 0.08f) velocity.coerceIn(-1f, 1f) else 0f
        return true
    }

    fun isSelected(id: String): Boolean = selectedId.value == id

    private fun selectedItem(): Item? {
        val ids = orderedIds()
        if (ids.isEmpty()) return null
        val id = selectedId.value
        if (id == null || !registry.containsKey(id)) {
            val first = ids.first()
            selectedId.value = first
            selectedIndex.intValue = 0
            return registry[first]
        }
        return registry[id]
    }
}

@Composable
internal fun ControllerAutoScroll(scroll: ScrollState) {
    val density = LocalDensity.current
    // Keeping the selected row on-screen is handled per-row by bringIntoView()
    // in controllerFocusable, which uses the ACTUAL measured layout. The old
    // estimate here (selectedIndex * fixed 44dp row height) over/under-scrolled
    // because rows with descriptions are taller, so it "fought" the selection.
    // This loop only drives the optional right-stick free scroll.
    LaunchedEffect(scroll) {
        var lastFrame = withFrameNanos { it }
        while (true) {
            val frame = withFrameNanos { it }
            val dt = ((frame - lastFrame).coerceAtMost(50_000_000L)).toFloat() / 1_000_000_000f
            lastFrame = frame
            val velocity = SettingsControllerNav.scrollVelocity.floatValue
            if (abs(velocity) > 0.08f && scroll.maxValue > 0) {
                val pxPerSecond = with(density) { 1500.dp.toPx() }
                scroll.scrollBy(velocity * pxPerSecond * dt)
            }
        }
    }
}

internal fun Modifier.controllerFocusable(
    controllerId: String? = null,
    shape: RoundedCornerShape = RoundedCornerShape(16.dp),
    onConfirm: (() -> Unit)? = null,
    onLeft: (() -> Unit)? = null,
    onRight: (() -> Unit)? = null,
    layer: String? = null,
    // False for a control that draws its own selection, as the toy portals' spots do
    ring: Boolean = true,
    // What Triangle does on it (SettingsControllerNav.secondary)
    onSecondary: (() -> Unit)? = null,
    // False inside a list that scrolls itself to the selection: this request scrolls as little as
    // shows the control, and a second scroll at once cancels the list's (the avatar grid's Down)
    scrollIntoView: Boolean = true,
    // The row's title and full description, opened by Square on a controller.
    info: Pair<String, String>? = null,
): Modifier = composed {
    // In the XMB (a settings tab composed for its lists, see XmbCollector), a button is an item
    // that does what the button does, named as the button is: by its id, which for most buttons
    // is its label's key. One that is not named so is left out of the list.
    com.armsx2.ui.xmb.LocalXmbCollector.current?.let { collector ->
        val label = controllerId?.let { com.armsx2.i18n.I18n.find(it) }
        if (label == null || onConfirm == null) return@composed Modifier
        val id = remember { Any() }
        val node = com.armsx2.ui.xmb.XmbNode.Action("c$controllerId", label, collector.icon) { onConfirm() }
        SideEffect { collector.put(id, node) }
        DisposableEffect(collector) { onDispose { collector.remove(id) } }
        return@composed Modifier.onGloballyPositioned { collector.place(id, it.positionInRoot().y) }
    }
    val navLayer = layer ?: LocalNavLayer.current
    var focused by remember { mutableStateOf(false) }
    val bringIntoView = remember { BringIntoViewRequester() }
    if (controllerId != null) {
        // Upsert the latest closures after every (re)composition so adjust /
        // confirm always run against the CURRENT value (SideEffect runs on each
        // successful recomposition, including the partial ones where only this
        // row re-runs). Remove on dispose so other tabs don't inherit the row.
        SideEffect {
            SettingsControllerNav.register(
                id = controllerId,
                onConfirm = onConfirm,
                onLeft = onLeft,
                onRight = onRight,
                layer = navLayer,
                onSecondary = onSecondary,
            )
            SettingsControllerNav.setInfo(controllerId, info)
        }
        DisposableEffect(controllerId) {
            onDispose {
                SettingsControllerNav.unregister(controllerId)
                SettingsControllerNav.setInfo(controllerId, null)
            }
        }
    }
    val selected = controllerId != null && SettingsControllerNav.isSelected(controllerId)
    if (controllerId != null) {
        // Scroll the selected row just into view using its real measured bounds.
        LaunchedEffect(selected) {
            if (selected && scrollIntoView) runCatching { bringIntoView.bringIntoView() }
        }
    }
    this
        .bringIntoViewRequester(bringIntoView)
        .then(
            if (controllerId != null)
                Modifier.onGloballyPositioned { SettingsControllerNav.setPosition(controllerId, it) }
            else Modifier,
        )
        .onFocusChanged { focused = it.isFocused }
        .onPreviewKeyEvent { event ->
            if (event.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
            when (event.key.nativeKeyCode) {
                AndroidKeyEvent.KEYCODE_DPAD_CENTER,
                AndroidKeyEvent.KEYCODE_ENTER,
                AndroidKeyEvent.KEYCODE_NUMPAD_ENTER -> {
                    onConfirm?.invoke()
                    onConfirm != null
                }
                // Left/Right adjust the value in place (stepper −/+, toggle off/on,
                // dropdown prev/next) when this row has an adjust handler. Consumed
                // only when a handler exists, so plain nav rows still let Left/Right
                // move focus. This is what makes sliders/steppers adjustable with a
                // controller when the row is driven by Compose focus (the settings
                // hub) rather than the registry's own adjust() path (the memcard
                // dialog, which consumes these keys upstream in the router).
                AndroidKeyEvent.KEYCODE_DPAD_LEFT -> {
                    onLeft?.invoke()
                    onLeft != null
                }
                AndroidKeyEvent.KEYCODE_DPAD_RIGHT -> {
                    onRight?.invoke()
                    onRight != null
                }
                else -> false
            }
        }
        .then(
            // Only while the pad drives the UI: Compose focus lands on controls by itself (the
            // first focusable one when the game surface lets go), and under touch a ring there is
            // a selection nobody made.
            if (ring && (focused || selected) && com.armsx2.ui.common.PadInput.active.value) {
                // Driver-safe selection ring: solid inner + translucent outer border. We
                // deliberately avoid Modifier.shadow with a custom ambient/spot color here —
                // Adreno / Mali / Turnip drivers frequently ignore the tint and render the
                // elevation shadow as an ugly opaque BLACK box behind the row (visible only
                // under controller nav, which is what sets `selected`; touch never does).
                // Borders render identically on every driver.
                Modifier
                    .border(3.dp, ringColor().copy(alpha = 0.30f), shape)
                    .border(1.5.dp, ringColor(), shape)
            } else {
                Modifier
            }
        )
        .focusable()
}

/** Thin horizontal divider with left-anchored fade. Mirrors InGameOverlay's
 *  MenuDivider so settings rows tie visually into the existing overlay. */
@Composable
fun SettingsDivider() {
    if (com.armsx2.ui.xmb.LocalXmbCollector.current != null) return
    Box(
        Modifier
            .fillMaxWidth()
            .height(1.dp)
            .background(
                Brush.horizontalGradient(
                    listOf(MaterialTheme.colorScheme.outline.copy(alpha = 0.55f), Color.Transparent)
                )
            ),
    )
}

/** Collapsible settings section: a tappable header (▸ collapsed / ▾ expanded) that
 *  shows or hides its content. Controller-focusable so a gamepad can open it. Shared
 *  by the Fixes / Pad / Performance / Renderer tabs to de-bloat long settings lists.
 *  [initiallyExpanded] lets a tab open its most-used section by default.
 *
 *  This is the de-bloating that the settings screens were built around, and it had stopped
 *  happening: the header rendered as plain text and `content()` was called unconditionally, with
 *  `initiallyExpanded` marked UNUSED_PARAMETER. Every tab was therefore one flat list of every
 *  option it owns — the reason the settings became unusable in landscape. Restoring it shortens
 *  Pad / Renderer / Performance / Advanced all at once.
 *
 *  State is [rememberSaveable] so a rotation does not re-collapse what the user just opened —
 *  landscape being exactly where the long lists hurt most. */
@Composable
fun CollapsibleSection(
    title: String,
    initiallyExpanded: Boolean = false,
    content: @Composable () -> Unit,
) {
    // In the XMB: a list of its own, holding the section's rows.
    com.armsx2.ui.xmb.LocalXmbCollector.current?.let { c ->
        com.armsx2.ui.xmb.XmbCollectedSection(c, "c${androidx.compose.runtime.currentCompositeKeyHash}", title, content = content)
        return
    }
    var expanded by androidx.compose.runtime.saveable.rememberSaveable(title) {
        mutableStateOf(initiallyExpanded)
    }
    val toggle = {
        expanded = !expanded
        com.armsx2.MenuSfx.play(
            if (expanded) com.armsx2.MenuSfx.Event.TOGGLE_ON else com.armsx2.MenuSfx.Event.TOGGLE_OFF
        )
    }
    Spacer(Modifier.height(12.dp))
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .controllerFocusable("section.$title", onConfirm = toggle)
            .clickable(onClick = toggle)
            .padding(horizontal = 8.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            title,
            color = MaterialTheme.colorScheme.primary,
            fontSize = 18.sp,
            fontWeight = FontWeight.Bold,
            modifier = Modifier.weight(1f),
        )
        Text(
            if (expanded) "▾" else "▸",
            color = MaterialTheme.colorScheme.primary,
            fontSize = 18.sp,
            fontWeight = FontWeight.Bold,
        )
    }
    // Collapsed content is not composed at all, so its rows also drop out of the controller-focus
    // registry — a pad cannot land on a setting the user cannot see.
    if (expanded) content()
}

@Composable
fun HelpText(text: String, modifier: Modifier = Modifier) {
    if (com.armsx2.ui.xmb.LocalXmbCollector.current != null) return
    Text(
        text = text,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        fontSize = 14.sp,
        lineHeight = 20.sp,
        modifier = modifier.padding(horizontal = 8.dp, vertical = 8.dp),
    )
}

/** Toggle row — label on left, status text on right. Tapping anywhere
 *  on the row flips the value via [onChange]. [controllerId] replaces the label-based nav id
 *  where labels can repeat on one screen (All Core Settings); settings search finds rows by
 *  the default one. */
@Composable
fun ToggleRow(
    label: String,
    value: Boolean,
    description: String? = null,
    controllerId: String? = null,
    notDefault: Boolean = false,
    onChange: (Boolean) -> Unit,
) {
    // In the XMB: a setting with On and Off.
    com.armsx2.ui.xmb.LocalXmbCollector.current?.let { c ->
        com.armsx2.ui.xmb.XmbCollected(
            c,
            com.armsx2.ui.xmb.XmbNode.Setting(
                key = "c${androidx.compose.runtime.currentCompositeKeyHash}",
                title = label,
                icon = c.icon,
                // The XMB plays its own sounds.
                editor = com.armsx2.ui.xmb.XmbEditor.Toggle({ value }, onChange),
                value = { if (value) c.on else c.off },
                description = description,
                changed = { notDefault },
            ),
        )
        return
    }
    // Menu SFX: a distinct on/off blip on every flip. Touch, the switch, and the controller's
    // confirm/left/right all route through this, so one wrapper covers every input path; the
    // left/right guards below keep it silent when nothing actually changes.
    val emit: (Boolean) -> Unit = {
        com.armsx2.MenuSfx.play(if (it) com.armsx2.MenuSfx.Event.TOGGLE_ON else com.armsx2.MenuSfx.Event.TOGGLE_OFF)
        onChange(it)
    }
    Surface(
        onClick = { emit(!value) },
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 5.dp)
            .controllerFocusable(
                controllerId = controllerId ?: "toggle:$label",
                info = description?.let { label to it },
                onConfirm = { emit(!value) },
                onLeft = { if (value) emit(false) },
                onRight = { if (!value) emit(true) },
            ),
        shape = RoundedCornerShape(22.dp),
        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.72f),
        border = androidx.compose.foundation.BorderStroke(
            1.dp,
            MaterialTheme.colorScheme.outline.copy(alpha = 0.46f),
        ),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier
                .fillMaxWidth()
                .defaultMinSize(minHeight = if (description == null) 64.dp else 78.dp)
                .padding(horizontal = 16.dp, vertical = 12.dp),
        ) {
            Column(modifier = Modifier.weight(1f)) {
                if (notDefault) NotDefaultLabel()
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(label, color = MaterialTheme.colorScheme.onSurface, fontSize = 18.sp, lineHeight = 23.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
                    if (description != null) InfoHint(label, description)
                }
                if (description != null) {
                    Spacer(Modifier.height(3.dp))
                    Text(
                        description,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        fontSize = 14.sp,
                        lineHeight = 19.sp,
                        maxLines = 3,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            Spacer(Modifier.width(12.dp))
            Switch(checked = value, onCheckedChange = emit)
        }
    }
}

/** Integer slider row — label + current value on top line, custom slim
 *  slider below. Replaces Material3's chunky default with a Canvas-drawn
 *  slider that matches the overlay's thin-line aesthetic: 3dp track,
 *  tick dots at each discrete step, 5dp thumb with a soft halo. Drag
 *  and tap-to-position both update the value.
 *
 *  [onReset], when non-null, puts a Reset chip on the row and wires the controller's
 *  confirm button to it. Pass null when the value already IS the default — "is there
 *  something to reset" is the caller's question to answer, and it's the same question as
 *  "should the chip show", so the nullability carries both rather than making callers keep
 *  a separate flag in sync. Confirm is otherwise dead on a slider row (left/right do the
 *  adjusting), so this costs the controller no extra focus stops. */
@Composable
fun IntSliderRow(
    label: String,
    value: Int,
    min: Int,
    max: Int,
    description: String? = null,
    valueFormatter: (Int) -> String = { it.toString() },
    onReset: (() -> Unit)? = null,
    notDefault: Boolean = false,
    onChange: (Int) -> Unit,
) {
    // In the XMB: a slider in the side panel.
    com.armsx2.ui.xmb.LocalXmbCollector.current?.let { c ->
        com.armsx2.ui.xmb.XmbCollected(
            c,
            com.armsx2.ui.xmb.XmbNode.Setting(
                key = "c${androidx.compose.runtime.currentCompositeKeyHash}",
                title = label,
                icon = c.icon,
                editor = com.armsx2.ui.xmb.XmbEditor.Range(
                    min = min.toFloat(),
                    max = max.toFloat(),
                    step = com.armsx2.ui.xmb.xmbIntStep(min, max),
                    get = { value.toFloat() },
                    set = { v -> onChange(Math.round(v).coerceIn(min, max)) },
                    format = { v -> valueFormatter(Math.round(v).coerceIn(min, max)) },
                ),
                value = { valueFormatter(value) },
                description = description,
                changed = { notDefault },
            ),
        )
        return
    }
    // Include the call-site composite-key hash so two sliders that happen to share a
    // label (e.g. the OSD-scale and border-scale rows both labelled "UI Size") get
    // DISTINCT registry ids — otherwise one overwrites the other and the controller
    // skips right over it.
    val sliderId = "slider:$label:${androidx.compose.runtime.currentCompositeKeyHash}"
    // Menu SFX: a soft tick as the value changes (throttled in MenuSfx so a touch drag ticks
    // instead of buzzing) and the reset blip on Reset. Both cover touch and controller — the
    // DiscreteSlider drag / reset chip and the controller's left/right/confirm route through here.
    val onChangeSfx: (Int) -> Unit = { com.armsx2.MenuSfx.play(com.armsx2.MenuSfx.Event.SLIDER); onChange(it) }
    val onResetSfx: (() -> Unit)? = onReset?.let { r -> { com.armsx2.MenuSfx.play(com.armsx2.MenuSfx.Event.RESET); r() } }
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 5.dp)
            .controllerFocusable(
                controllerId = sliderId,
                info = description?.let { label to it },
                onConfirm = onResetSfx,
                onLeft = { onChangeSfx((value - 1).coerceAtLeast(min)) },
                onRight = { onChangeSfx((value + 1).coerceAtMost(max)) },
            ),
        shape = RoundedCornerShape(22.dp),
        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.72f),
        border = androidx.compose.foundation.BorderStroke(
            1.dp,
            MaterialTheme.colorScheme.outline.copy(alpha = 0.46f),
        ),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .defaultMinSize(minHeight = if (description == null) 76.dp else 94.dp)
                .padding(horizontal = 16.dp, vertical = 12.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(modifier = Modifier.weight(1f)) {
                    if (notDefault) NotDefaultLabel()
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(label, color = MaterialTheme.colorScheme.onSurface, fontSize = 18.sp, lineHeight = 23.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
                        if (description != null) InfoHint(label, description)
                    }
                    if (description != null) {
                        Spacer(Modifier.height(3.dp))
                        Text(
                            description,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            fontSize = 14.sp,
                            lineHeight = 19.sp,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
                TypeableSliderValue(valueFormatter(value)) { typed ->
                    sliderStepForTyped(typed, min, max, valueFormatter)?.let { if (it != value) onChangeSfx(it) }
                }
                if (onReset != null) {
                    Spacer(Modifier.width(10.dp))
                    // Its own Surface rather than a registry row: the controller reaches
                    // this through the slider's confirm, so a second focus stop per
                    // modified parameter would only pad the D-pad walk.
                    Surface(
                        onClick = onResetSfx ?: onReset,
                        shape = RoundedCornerShape(12.dp),
                        color = MaterialTheme.colorScheme.primary.copy(alpha = 0.16f),
                    ) {
                        Text(
                            str("action.reset"),
                            color = MaterialTheme.colorScheme.primary,
                            fontSize = 13.sp,
                            fontWeight = FontWeight.SemiBold,
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                        )
                    }
                }
            }
            Spacer(Modifier.height(8.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                SliderStepArrow(SLIDER_DOWN_GLYPH, str("common.decrease"), enabled = value > min) {
                    if (value > min) onChangeSfx(value - 1)
                }
                DiscreteSlider(
                    value = value,
                    min = min,
                    max = max,
                    onChange = onChangeSfx,
                    modifier = Modifier.weight(1f),
                )
                SliderStepArrow(SLIDER_UP_GLYPH, str("common.increase"), enabled = value < max) {
                    if (value < max) onChangeSfx(value + 1)
                }
            }
        }
    }
}

/** A sideways swipe moves to the next or previous tab: [onSwipe] gets 1 for a swipe to the left
 *  (the next tab) and -1 for one to the right. A slider or a row that scrolls sideways takes the
 *  drag first and keeps it, and a vertical drag is left to the page's scroll. Once a swipe is ours
 *  it is consumed, which also stops the row it started on from taking it as a tap. */
internal fun Modifier.swipeBetweenTabs(onSwipe: (Int) -> Unit): Modifier = composed {
    val latest by rememberUpdatedState(onSwipe)
    pointerInput(Unit) {
        val slop = viewConfiguration.touchSlop
        val distance = 72.dp.toPx()
        awaitEachGesture {
            val pointer = awaitFirstDown(requireUnconsumed = false).id
            var dx = 0f
            var dy = 0f
            var mode = 0 // 0 undecided, 1 a swipe between tabs, 2 someone else's
            while (true) {
                val change = awaitPointerEvent(PointerEventPass.Main).changes.firstOrNull { it.id == pointer } ?: break
                if (!change.pressed) break
                if (mode == 0 && change.isConsumed) mode = 2
                val d = change.positionChange()
                dx += d.x
                dy += d.y
                if (mode == 0 && (abs(dx) > slop || abs(dy) > slop)) mode = if (abs(dx) > abs(dy) * 1.5f) 1 else 2
                if (mode == 1) change.consume()
            }
            if (mode == 1 && abs(dx) >= distance) latest(if (dx < 0) 1 else -1)
        }
    }
}

internal const val SLIDER_DOWN_GLYPH = "‹"
internal const val SLIDER_UP_GLYPH = "›"

/** One step down or up, at either end of a slider's track: landing the thumb on an exact value is
 *  fiddly on a small screen. Holding the arrow keeps stepping. Not a controller stop of its own,
 *  since left and right on the slider row already step. */
@Composable
internal fun SliderStepArrow(glyph: String, description: String, enabled: Boolean, onStep: () -> Unit) {
    val latestOnStep by rememberUpdatedState(onStep)
    val color = MaterialTheme.colorScheme.primary
    Box(
        modifier = Modifier
            .size(34.dp)
            .clip(CircleShape)
            .semantics {
                contentDescription = description
                role = Role.Button
            }
            .pointerInput(Unit) {
                awaitEachGesture {
                    awaitFirstDown().consume()
                    latestOnStep()
                    // A tap is one step; held past the first pause, it steps until released.
                    var wait = 420L
                    while (true) {
                        val released = withTimeoutOrNull(wait) { waitForUpOrCancellation(); true } ?: false
                        if (released) break
                        latestOnStep()
                        wait = 70L
                    }
                }
            },
        contentAlignment = Alignment.Center,
    ) {
        Text(
            glyph,
            color = if (enabled) color else color.copy(alpha = 0.32f),
            fontSize = 26.sp,
            lineHeight = 26.sp,
            fontWeight = FontWeight.Bold,
        )
    }
}

/** A slider's value, which can be tapped to type one. [onSubmit] gets the text as typed; the
 *  slider decides what it means (see [sliderStepForTyped]). */
@Composable
internal fun TypeableSliderValue(text: String, onSubmit: (String) -> Unit) {
    val color = MaterialTheme.colorScheme.primary
    var editing by remember { mutableStateOf(false) }
    if (!editing) {
        Text(
            text,
            color = color,
            fontSize = 17.sp,
            fontWeight = FontWeight.Bold,
            modifier = Modifier
                .clip(RoundedCornerShape(8.dp))
                .clickable { editing = true }
                .padding(horizontal = 4.dp, vertical = 2.dp),
        )
    } else {
        val start = remember { firstNumberIn(text)?.let(::plainNumber).orEmpty() }
        var field by remember { mutableStateOf(TextFieldValue(start, TextRange(0, start.length))) }
        val focus = remember { FocusRequester() }
        val keyboard = LocalSoftwareKeyboardController.current
        var hadFocus by remember { mutableStateOf(false) }
        val finish = {
            if (editing) {
                editing = false
                keyboard?.hide()
                onSubmit(field.text)
            }
        }
        LaunchedEffect(Unit) { focus.requestFocus() }
        BasicTextField(
            value = field,
            onValueChange = { field = it },
            singleLine = true,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal, imeAction = ImeAction.Done),
            keyboardActions = KeyboardActions(onDone = { finish() }),
            textStyle = TextStyle(color = color, fontSize = 17.sp, fontWeight = FontWeight.Bold, textAlign = TextAlign.End),
            cursorBrush = SolidColor(color),
            modifier = Modifier
                .width(92.dp)
                .focusRequester(focus)
                .onFocusChanged { if (it.isFocused) hadFocus = true else if (hadFocus) finish() }
                .border(1.5.dp, color, RoundedCornerShape(8.dp))
                .padding(horizontal = 8.dp, vertical = 4.dp),
        )
    }
}

/** The first number in a slider label ("59.94 Hz" is 59.94, "2×" is 2), or null for one with
 *  none ("Off"). A decimal comma counts, since labels are formatted in the user's locale. */
internal fun firstNumberIn(text: String): Double? =
    Regex("-?\\d+(?:[.,]\\d+)?").find(text)?.value?.replace(',', '.')?.toDoubleOrNull()

private fun plainNumber(d: Double): String = if (d % 1.0 == 0.0) d.toLong().toString() else d.toString()

/** The step of [min]..[max] whose label shows the number typed, or the closest one, so a value is
 *  typed in the units the slider shows rather than its internal step. A step labelled without a
 *  number ("Off", "Unlimited") is chosen by typing its label, or a number past that end. */
internal fun sliderStepForTyped(typed: String, min: Int, max: Int, format: (Int) -> String): Int? {
    val text = typed.trim()
    if (text.isEmpty()) return null
    val number = firstNumberIn(text)
        ?: return (min..max).firstOrNull { format(it).equals(text, ignoreCase = true) }
    var best: Int? = null
    var bestDistance = Double.MAX_VALUE
    var lowest = Double.MAX_VALUE
    var highest = -Double.MAX_VALUE
    for (step in min..max) {
        val shown = firstNumberIn(format(step)) ?: continue
        lowest = minOf(lowest, shown)
        highest = maxOf(highest, shown)
        val distance = abs(shown - number)
        if (distance < bestDistance) { best = step; bestDistance = distance }
    }
    if (number < lowest && firstNumberIn(format(min)) == null) return min
    if (number > highest && firstNumberIn(format(max)) == null) return max
    return best
}

/** Custom slim discrete slider. Canvas-drawn so we don't have to fight
 *  Material's default touch target / thumb sizing. The thumb sits at the
 *  current step, tick dots mark every step in the range, and the active
 *  track fills from min to the current value in PS2 blue. */
@Composable
private fun DiscreteSlider(
    value: Int,
    min: Int,
    max: Int,
    onChange: (Int) -> Unit,
    modifier: Modifier = Modifier,
) {
    val steps = (max - min).coerceAtLeast(1)
    val frac = ((value - min).toFloat() / steps.toFloat()).coerceIn(0f, 1f)
    // pointerInput is keyed only on (min, max), so its gesture coroutine captures
    // the onChange lambda from first composition and never restarts. That stale
    // lambda also captures a stale Settings snapshot, so editing one slider after
    // another reverted the first (the EE Cycle Rate/Skip bug). Route every gesture
    // through the always-current lambda instead.
    val latestOnChange by rememberUpdatedState(onChange)
    val activeColor = MaterialTheme.colorScheme.primary
    val inactiveTrackColor = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.12f)
    val inactiveTickColor = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.35f)
    val thumbHighlight = MaterialTheme.colorScheme.onPrimary

    Box(
        modifier = modifier
            .fillMaxWidth()
            .height(28.dp)
            .pointerInput(min, max) {
                // -- Approach C: axis-arbitrated gesture, built from first principles on
                // awaitPointerEvent so the parent verticalScroll and this slider never
                // both act on the same drag.
                //
                // The slider lives inside a Column with Modifier.verticalScroll. That
                // scroll container installs its OWN pointer handler that, once it detects
                // vertical touch-slop, starts consuming the drag (marking each change as
                // consumed) to move the list. Our handler must therefore:
                //   1. Never mutate the value on a bare touch-down (the OLD bug: down
                //      immediately jogged the slider even when the user meant to scroll).
                //   2. Wait past touch-slop and decide by DOMINANT AXIS:
                //        - vertical wins  -> do nothing, leave the change UNconsumed so
                //          the parent verticalScroll takes over and scrolls the list.
                //        - horizontal wins -> claim the pointer (consume) and drive the
                //          value, following the finger live until lift.
                //   3. Stay ONE awaitEachGesture so tap + drag share the same pointer and
                //      a drag doesn't stall after its first jump (the OTHER old bug).
                //   4. Route every value write through latestOnChange (never the captured
                //      onChange), so editing this slider can't revert a sibling.
                val edgePx = 6.dp.toPx()
                fun frac(x: Float): Float {
                    val usable = (size.width - edgePx * 2).coerceAtLeast(1f)
                    return ((x - edgePx) / usable).coerceIn(0f, 1f)
                }
                fun commit(x: Float) {
                    latestOnChange(min + (frac(x) * steps).roundToInt())
                }
                val slop = viewConfiguration.touchSlop

                awaitEachGesture {
                    // awaitFirstDown(requireUnconsumed = false): suspends until the first
                    // pointer presses inside our bounds, returning that PointerInputChange.
                    // We do NOT consume it and we do NOT touch the value yet — a touch-down
                    // that turns into a vertical scroll must leave the slider untouched.
                    val down = awaitFirstDown(requireUnconsumed = false)
                    val pointerId: PointerId = down.id
                    var totalDx = 0f
                    var totalDy = 0f
                    var mode = 0 // 0 = undecided, 1 = horizontal (ours), 2 = vertical (parent's)

                    // Accumulate motion until we cross touch-slop, then lock the axis.
                    // Pass ordering is the whole reason this works: the slider is a
                    // DESCENDANT of the verticalScroll node, and on PointerEventPass.Main
                    // events dispatch child -> ancestor. So on Main WE (the child) see each
                    // move BEFORE verticalScroll does. If we lock horizontal and consume,
                    // the parent never gets an unconsumed move and cannot scroll. If we lock
                    // vertical and DON'T consume, verticalScroll — running right after us on
                    // the same Main event — receives the unconsumed move and scrolls. The
                    // isConsumed early-out below is a belt-and-suspenders guard for the rare
                    // case some other node consumed first; it is not the primary mechanism.
                    while (mode == 0) {
                        val event = awaitPointerEvent(PointerEventPass.Main)
                        val change = event.changes.firstOrNull { it.id == pointerId } ?: break
                        if (!change.pressed) break // lifted before slop -> treat as tap below

                        // If an ancestor already consumed this change (e.g. the parent's
                        // vertical-scroll handler locked the drag), concede: vertical wins,
                        // stop arbitrating, and never write the value.
                        if (change.isConsumed) { mode = 2; break }

                        val d = change.positionChange() // per-event delta in local px
                        totalDx += d.x
                        totalDy += d.y
                        if (abs(totalDx) >= slop || abs(totalDy) >= slop) {
                            // Dominant-axis decision at the moment slop is first crossed.
                            mode = if (abs(totalDx) >= abs(totalDy)) 1 else 2
                        }
                    }

                    when (mode) {
                        1 -> {
                            // Horizontal drag is ours. Seed the value from the current finger
                            // position, then follow it live. Consume each change so the parent
                            // verticalScroll can't also steal this gesture.
                            var pos = down.position.x + totalDx
                            commit(pos)
                            var active = true
                            while (active) {
                                val event = awaitPointerEvent(PointerEventPass.Main)
                                val change = event.changes.firstOrNull { it.id == pointerId }
                                if (change == null || !change.pressed) { active = false }
                                else {
                                    pos = change.position.x
                                    commit(pos)
                                    change.consume() // claim it; blocks parent scroll
                                }
                            }
                        }
                        2 -> {
                            // Vertical won (or the parent already claimed it). Do nothing:
                            // leave every change UNconsumed so Modifier.verticalScroll drives
                            // the list. The slider value is never modified.
                        }
                        else -> {
                            // mode == 0: the arbitration loop exited via the !change.pressed
                            // break (the pointer lifted) before either axis crossed slop. That
                            // is exactly a clean tap. Because total motion stayed under
                            // touch-slop it cannot have been the start of a scroll, so it is
                            // safe to set the value to the tapped position (spec nice-to-have).
                            if (abs(totalDx) < slop && abs(totalDy) < slop) {
                                commit(down.position.x + totalDx)
                            }
                        }
                    }
                }
            },
    ) {
        Canvas(modifier = Modifier.fillMaxSize()) {
            val edgePx = 6.dp.toPx()
            val usable = (size.width - edgePx * 2).coerceAtLeast(1f)
            val centerY = size.height / 2f
            val trackThickness = 4.dp.toPx()
            val trackY = centerY - trackThickness / 2f

            // Inactive track (full width between edge insets).
            drawRoundRect(
                color = inactiveTrackColor,
                topLeft = Offset(edgePx, trackY),
                size = Size(usable, trackThickness),
                cornerRadius = CornerRadius(trackThickness / 2f),
            )
            // Active fill (min → current value).
            drawRoundRect(
                color = activeColor,
                topLeft = Offset(edgePx, trackY),
                size = Size(usable * frac, trackThickness),
                cornerRadius = CornerRadius(trackThickness / 2f),
            )

            // Tick dots — only when the step count is small enough to read.
            // Cycle Rate is -3..3 (7 steps), Cycle Skip is 0..3 (4 steps),
            // both well within range. For wider sliders the ticks would
            // crowd, so we skip them.
            if (steps in 2..12) {
                val tickRadius = 2.dp.toPx()
                for (i in 0..steps) {
                    val tickFrac = i.toFloat() / steps
                    val tickX = edgePx + usable * tickFrac
                    val onActive = tickFrac <= frac
                    drawCircle(
                        color = if (onActive) activeColor else inactiveTickColor,
                        radius = tickRadius,
                        center = Offset(tickX, centerY),
                    )
                }
            }

            // Thumb: outer halo + solid body + inner highlight pip. The
            // halo softens the dot against the dim backdrop without making
            // the thumb feel as heavy as Material's default 20dp circle.
            val thumbX = edgePx + usable * frac
            drawCircle(
                color = activeColor.copy(alpha = 0.25f),
                radius = 11.dp.toPx(),
                center = Offset(thumbX, centerY),
            )
            drawCircle(
                color = activeColor,
                radius = 8.dp.toPx(),
                center = Offset(thumbX, centerY),
            )
            drawCircle(
                color = thumbHighlight,
                radius = 2.5.dp.toPx(),
                center = Offset(thumbX, centerY),
            )
        }
    }
}

/** Segmented chooser row — label on left, horizontal chip strip on right.
 *  Each option is a tappable chip; selected chip highlights in PS2 blue.
 *  Suitable for short option lists (3–6) — for longer lists prefer a
 *  dropdown widget (TODO when needed). */
@Composable
fun SegmentedRow(
    label: String,
    options: List<String>,
    selectedIndex: Int,
    description: String? = null,
    notDefault: Boolean = false,
    /** Names the row for controller navigation; two rows with the same label need different ones. */
    controllerKey: String = label,
    onChange: (Int) -> Unit,
) {
    com.armsx2.ui.xmb.LocalXmbCollector.current?.let { c ->
        xmbChoice(c, label, options, selectedIndex, description, notDefault, onChange)
        return
    }
    // Menu SFX: a select blip when the chosen option changes — covers the chip tap and the
    // controller's confirm/left/right, which all route through onChange.
    val emit: (Int) -> Unit = { com.armsx2.MenuSfx.play(com.armsx2.MenuSfx.Event.SELECT); onChange(it) }
    Box(
        Modifier
            .fillMaxWidth()
            .padding(vertical = 5.dp)
            .clip(RoundedCornerShape(22.dp))
            .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.72f))
            .border(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.46f), RoundedCornerShape(22.dp))
            .controllerFocusable(
                controllerId = "segmented:$controllerKey",
                info = description?.let { label to it },
                onConfirm = {
                    if (options.isNotEmpty())
                        emit((selectedIndex + 1).floorMod(options.size))
                },
                onLeft = {
                    if (options.isNotEmpty())
                        emit((selectedIndex - 1).coerceAtLeast(0))
                },
                onRight = {
                    if (options.isNotEmpty())
                        emit((selectedIndex + 1).coerceAtMost(options.lastIndex))
                },
            )
            .padding(vertical = 14.dp),
        contentAlignment = Alignment.CenterStart,
    ) {
        Column {
            if (notDefault) NotDefaultLabel(Modifier.padding(horizontal = 16.dp))
            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(label, color = MaterialTheme.colorScheme.onSurface, fontSize = 18.sp, lineHeight = 23.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
                if (description != null) InfoHint(label, description)
            }
            if (description != null) {
                Spacer(Modifier.height(3.dp))
                Text(
                    description,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    fontSize = 14.sp,
                    lineHeight = 19.sp,
                    maxLines = 3,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(horizontal = 16.dp),
                )
            }
            Spacer(Modifier.height(10.dp))
            Row(
                modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 16.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                options.forEachIndexed { idx, option ->
                    val on = idx == selectedIndex
                    Box(
                        Modifier
                            .defaultMinSize(minHeight = 42.dp)
                            .clip(RoundedCornerShape(12.dp))
                            .background(if (on) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surface)
                            .border(
                                1.dp,
                                if (on) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outline.copy(alpha = 0.55f),
                                RoundedCornerShape(12.dp),
                            )
                            .clickable { emit(idx) }
                            .padding(horizontal = 13.dp, vertical = 8.dp),
                    ) {
                        Text(
                            option,
                            color = if (on) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                            fontSize = 14.sp,
                            fontWeight = FontWeight.Bold,
                        )
                    }
                }
            }
        }
    }
}

/** Multi-row variant for longer option lists. Keeps deinterlacing / hardware
 *  download choices readable inside the compact in-game overlay instead of
 *  letting a long chip strip run off-screen. */
@Composable
fun SegmentedGridRow(
    label: String,
    options: List<String>,
    selectedIndex: Int,
    columns: Int = 3,
    description: String? = null,
    controllerId: String? = null,
    notDefault: Boolean = false,
    onChange: (Int) -> Unit,
) {
    com.armsx2.ui.xmb.LocalXmbCollector.current?.let { c ->
        xmbChoice(c, label, options, selectedIndex, description, notDefault, onChange)
        return
    }
    Box(
        Modifier
            .fillMaxWidth()
            .padding(vertical = 5.dp)
            .clip(RoundedCornerShape(22.dp))
            .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.72f))
            .border(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.46f), RoundedCornerShape(22.dp))
            .controllerFocusable(
                controllerId = controllerId ?: "segmented-grid:$label",
                info = description?.let { label to it },
                onConfirm = {
                    if (options.isNotEmpty())
                        onChange((selectedIndex + 1).floorMod(options.size))
                },
                onLeft = {
                    if (options.isNotEmpty())
                        onChange((selectedIndex - 1).coerceAtLeast(0))
                },
                onRight = {
                    if (options.isNotEmpty())
                        onChange((selectedIndex + 1).coerceAtMost(options.lastIndex))
                },
            )
            .padding(horizontal = 16.dp, vertical = 14.dp),
        contentAlignment = Alignment.CenterStart,
    ) {
        Column {
            if (notDefault) NotDefaultLabel()
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(label, color = MaterialTheme.colorScheme.onSurface, fontSize = 18.sp, lineHeight = 23.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
                if (description != null) InfoHint(label, description)
            }
            if (description != null) {
                Spacer(Modifier.height(3.dp))
                Text(
                    description,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    fontSize = 14.sp,
                    lineHeight = 19.sp,
                    maxLines = 3,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Spacer(Modifier.height(10.dp))
            val visibleColumns = columns.coerceIn(1, 3)
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                options.chunked(visibleColumns).forEachIndexed { rowIndex, rowOptions ->
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                        rowOptions.forEachIndexed { colIndex, option ->
                            val idx = rowIndex * visibleColumns + colIndex
                            val on = idx == selectedIndex
                            Box(
                                Modifier
                                    .weight(1f)
                                    .defaultMinSize(minHeight = 50.dp)
                                    .clip(RoundedCornerShape(12.dp))
                                    .background(if (on) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surface)
                                    .border(
                                        1.dp,
                                        if (on) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outline.copy(alpha = 0.55f),
                                        RoundedCornerShape(12.dp),
                                    )
                                    .clickable { onChange(idx) }
                                    .padding(horizontal = 7.dp, vertical = 8.dp),
                                contentAlignment = Alignment.Center,
                            ) {
                                Text(
                                    option,
                                    color = if (on) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                                    fontSize = 14.sp,
                                    lineHeight = 17.sp,
                                    fontWeight = FontWeight.Bold,
                                    maxLines = 2,
                                    textAlign = TextAlign.Center,
                                )
                            }
                        }
                        repeat(visibleColumns - rowOptions.size) {
                            Spacer(Modifier.weight(1f))
                        }
                    }
                }
            }
        }
    }
}

/** Stock values, what the "Not default" line compares against. Settings() is a plain data class
 *  with constant defaults, so one shared instance is enough. */
internal val StockSettings by lazy { com.armsx2.config.Settings() }

/** True when [pick] reads something here other than it does in a stock Settings. Pick the stored
 *  field, not the index a row derives from it, so the answer does not depend on the row's layout. */
internal fun com.armsx2.config.Settings.notDefault(pick: (com.armsx2.config.Settings) -> Any?): Boolean =
    pick(this) != pick(StockSettings)

/** The red line above a row's title when its value is not the stock one. It exists so a setting
 *  changed long ago, or by someone else, cannot hide in plain sight: a tester went looking for why
 *  Killzone 3 crawled, and the PPU decoder on Interpreter looked like any other row. */
@Composable
internal fun NotDefaultLabel(modifier: Modifier = Modifier) {
    Text(
        str("settings.notDefault"),
        color = MaterialTheme.colorScheme.error,
        fontSize = 12.sp,
        lineHeight = 15.sp,
        fontWeight = FontWeight.Bold,
        modifier = modifier.padding(bottom = 2.dp),
    )
}

private fun Int.floorMod(modulus: Int): Int =
    if (modulus <= 0) 0 else ((this % modulus) + modulus) % modulus

@Composable
private fun InfoHint(title: String, message: String) {
    var open by remember { mutableStateOf(false) }
    // Square on this row (SettingsControllerNav.openInfo).
    val request = SettingsControllerNav.infoRequest.value
    LaunchedEffect(request) {
        if (request != null && request.first == title && request.second == message) {
            SettingsControllerNav.infoRequest.value = null
            open = true
        }
    }
    Box(
        modifier = Modifier
            .padding(start = 8.dp)
            .size(22.dp)
            .clip(androidx.compose.foundation.shape.CircleShape)
            .background(MaterialTheme.colorScheme.primaryContainer)
            .clickable { open = true },
        contentAlignment = Alignment.Center,
    ) {
        Text("i", color = MaterialTheme.colorScheme.primary, fontSize = 13.sp, fontWeight = FontWeight.Bold)
    }
    if (open) {
        androidx.compose.runtime.DisposableEffect(Unit) {
            com.armsx2.MenuSfx.play(com.armsx2.MenuSfx.Event.POPUP_OPEN)
            onDispose { com.armsx2.MenuSfx.play(com.armsx2.MenuSfx.Event.POPUP_CLOSE) }
        }
        AlertDialog(
            onDismissRequest = { open = false },
            title = { Text(title) },
            // AlertDialog does NOT scroll its text slot: a description longer than the slot was
            // simply CLIPPED mid-sentence with no way to reach the rest, which is most of the
            // longer setting explanations (reported against Low Latency Mode, which cuts off at
            // "...turning back off if the frame pacing"). Cap the height and scroll inside it.
            text = {
                Text(
                    message,
                    modifier = Modifier
                        .heightIn(max = 340.dp)
                        .verticalScroll(rememberScrollState()),
                )
            },
            confirmButton = {
                TextButton(onClick = { open = false }) { Text(str("action.close")) }
            },
        )
    }
}

/** A scroll indicator drawn down the right edge of a vertically-scrolled
 *  container, inside a DEDICATED right gutter so the rows never sit under it.
 *
 *  Layout (Approach C): the modifier reserves a fixed [gutter] column on the
 *  right via `.padding(end = gutter)` and draws the thumb INTO that gutter with
 *  a small [edgeInset] off the very edge, so:
 *    - sliders / rows are inset by [gutter] and can no longer be caught while
 *      you drag the scrollbar (the user's "too close" / "I still hit sliders"
 *      complaint), and
 *    - the bar reads as a proper, wider, grabbable indicator rather than a hair
 *      pinned to the pixel edge.
 *
 *  Modifier ORDER matters and is the whole trick:
 *    this.drawWithContent{…}.padding(end = gutter)
 *  drawWithContent is the OUTER node, so its `size.width` is the FULL width and
 *  it can paint the thumb in the gutter. padding is the INNER node, so it insets
 *  the scrollable content (the Column's rows) by [gutter], leaving that column
 *  empty for the bar. Because this whole modifier is applied AFTER
 *  `.verticalScroll(state)`, the gutter/inset belongs to the fixed viewport and
 *  does not scroll away.
 *
 *  Visible only when there IS content to scroll. The thumb's height reflects how
 *  much of the content fits on screen; its position reflects scroll progress.
 *  Non-interactive (indicator only) so it can never fight verticalScroll's own
 *  pointer handling — apply it right after `.verticalScroll(state)`. */
fun Modifier.verticalScrollbar(
    state: ScrollState,
    width: Dp = 4.dp,
    gutter: Dp = 6.dp,
    edgeInset: Dp = 1.dp,
    color: Color = Color(0x99718097),
    minThumb: Dp = 28.dp,
): Modifier = this
    .drawWithContent {
        drawContent()
        val max = state.maxValue
        if (max <= 0) return@drawWithContent // fits on screen -> no bar
        val viewport = size.height
        val content = viewport + max // total scrollable content height
        val w = width.toPx()
        val inset = edgeInset.toPx()
        val thumb = (viewport * viewport / content).coerceAtLeast(minThumb.toPx())
        val track = (viewport - thumb).coerceAtLeast(0f)
        val y = (state.value.toFloat() / max) * track
        // size.width is the FULL width here (drawWithContent is the outer node),
        // so the bar sits in the reserved gutter, inset from the very edge.
        drawRoundRect(
            color = color,
            topLeft = Offset(size.width - w - inset, y),
            size = Size(w, thumb),
            cornerRadius = CornerRadius(w / 2f, w / 2f),
        )
    }
    // Reserve the gutter: this padding is the INNER node, so it insets the
    // scrollable rows (not the bar) and keeps them out from under the indicator.
    .padding(end = gutter)

/** A row of choices, in the XMB: a setting whose choices open in the side panel. */
@Composable
private fun xmbChoice(
    c: com.armsx2.ui.xmb.XmbCollector,
    label: String,
    options: List<String>,
    selectedIndex: Int,
    description: String?,
    notDefault: Boolean,
    onChange: (Int) -> Unit,
) {
    com.armsx2.ui.xmb.XmbCollected(
        c,
        com.armsx2.ui.xmb.XmbNode.Setting(
            key = "c${androidx.compose.runtime.currentCompositeKeyHash}",
            title = label,
            icon = c.icon,
            editor = com.armsx2.ui.xmb.XmbEditor.Choice(options, { selectedIndex }, onChange),
            value = { options.getOrNull(selectedIndex).orEmpty() },
            description = description,
            changed = { notDefault },
        ),
    )
}

/** The selection ring: the app's blue, or white in XMB mode as the console marks what is selected. */
private fun ringColor(): Color = if (com.armsx2.ui.xmb.XmbMode.active.value) Color.White else focusBlue
