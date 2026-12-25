package com.armsx2.ui.common

import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.armsx2.i18n.str
import com.armsx2.ui.settings.SettingsControllerNav
import com.armsx2.ui.settings.controllerFocusable

/**
 * A yes/no confirmation that a controller can actually drive.
 *
 * NOT a Compose `Dialog`/`AlertDialog` on purpose. A Compose dialog is its own Android window and
 * grabs input focus, so controller KeyEvents are consumed there and never reach the Activity's
 * dispatchKeyEvent — which is where this app's D-pad navigation lives. A dialog therefore renders
 * a confirmation unreachable by pad (the same trap that made the old button-bind popup dead).
 * This draws inline in the caller's own Compose tree instead.
 *
 * While shown it claims [SettingsControllerNav.activeLayer], so only its own two buttons take
 * D-pad input and the selection can't escape into the screen behind the scrim.
 *
 * @param destructive tints Confirm as an error action — for irreversible things like a reset.
 */
@Composable
fun ConfirmOverlay(
    title: String,
    message: String,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
    confirmLabel: String = str("action.ok"),
    dismissLabel: String = str("action.cancel"),
    destructive: Boolean = false,
    /** Distinguishes concurrent overlays' nav ids. Only matters if two can ever be composed at once. */
    idPrefix: String = "confirm",
    /** Whether the confirm button does anything yet. Off while the action it starts is running,
     *  so a second press cannot start it twice. */
    confirmEnabled: Boolean = true,
    /** A second thing the question can be answered with, between Cancel and Confirm. */
    alternative: Pair<String, () -> Unit>? = null,
    /** Drawn between the message and the buttons. Anything focusable in here must register with
     *  SettingsControllerNav under the layer this overlay is given, or the pad will skip it. */
    extra: (@Composable (layer: String) -> Unit)? = null,
) {
    // Asked from a settings tab composed for the XMB's lists: the question goes in the XMB's own
    // dialog. Drawn here it would be out of sight, holding the pad's layer, and the XMB would stop
    // answering the pad.
    if (com.armsx2.ui.xmb.LocalXmbCollector.current != null && extra == null) {
        val xmb = com.armsx2.ui.xmb.XmbDialogs.target()
        if (xmb != null) {
            androidx.compose.runtime.LaunchedEffect(Unit) {
                com.armsx2.ui.xmb.XmbDialogs.ask(xmb, title, message, confirmLabel, dismissLabel, onConfirm, onDismiss, alternative)
            }
            return
        }
    }
    val layer = "confirm-overlay:$idPrefix"
    DisposableEffect(layer) {
        val previous = SettingsControllerNav.activeLayer.value
        SettingsControllerNav.activeLayer.value = layer
        // Drop the outside selection: that row is un-navigable now and would look stuck.
        SettingsControllerNav.clearSelection()
        onDispose {
            SettingsControllerNav.activeLayer.value = previous
            SettingsControllerNav.clearSelection()
        }
    }
    // Then take a selection of our own, once our buttons have registered (they register during
    // this composition, so it cannot happen in the DisposableEffect above). The layer above is
    // what keeps the cover grid behind the scrim from taking the pad; this gives the first press
    // a button to land on. Cancel, so the safe option is pre-focused on a destructive prompt.
    LaunchedEffect(layer) {
        var attempts = 0
        while (!SettingsControllerNav.selectById("$layer.cancel") && attempts < 10) {
            attempts++
            withFrameNanos {}
        }
    }

    Box(
        Modifier
            .fillMaxSize()
            .background(Color.Black.copy(alpha = 0.62f))
            // Swallow taps on the scrim so they can't reach the screen behind, and treat a tap
            // outside the card as Cancel. indication = null: a ripple across the whole scrim
            // looks like a bug.
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                onClick = onDismiss,
            ),
        contentAlignment = Alignment.Center,
    ) {
        Surface(
            modifier = Modifier
                .padding(24.dp)
                .widthIn(max = 420.dp)
                // Absorb taps on the card itself, or the scrim's dismiss fires through it.
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    onClick = {},
                ),
            shape = RoundedCornerShape(20.dp),
            color = MaterialTheme.colorScheme.surface,
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.5f)),
            tonalElevation = 6.dp,
        ) {
            Column(Modifier.padding(20.dp)) {
                Text(
                    title,
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                )
                Spacer(Modifier.height(8.dp))
                Text(
                    message,
                    // A long one scrolls, so the buttons stay on a short screen.
                    modifier = Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState()),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                extra?.let { content ->
                    Spacer(Modifier.height(14.dp))
                    content(layer)
                }
                Spacer(Modifier.height(18.dp))
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.End,
                ) {
                    // Cancel first so it is the leftmost / first-focused item — the safe default
                    // for a destructive prompt.
                    ConfirmButton(
                        label = dismissLabel,
                        id = "$layer.cancel",
                        layer = layer,
                        onClick = onDismiss,
                        container = MaterialTheme.colorScheme.surfaceVariant,
                        content = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Spacer(Modifier.width(10.dp))
                    alternative?.let { (label, onClick) ->
                        ConfirmButton(
                            label = label,
                            id = "$layer.alternative",
                            layer = layer,
                            onClick = { if (confirmEnabled) onClick() },
                            container = MaterialTheme.colorScheme.primaryContainer,
                            content = MaterialTheme.colorScheme.onPrimaryContainer,
                        )
                        Spacer(Modifier.width(10.dp))
                    }
                    ConfirmButton(
                        label = confirmLabel,
                        id = "$layer.confirm",
                        layer = layer,
                        onClick = { if (confirmEnabled) onConfirm() },
                        container = if (destructive) MaterialTheme.colorScheme.errorContainer
                        else MaterialTheme.colorScheme.primaryContainer,
                        content = if (destructive) MaterialTheme.colorScheme.onErrorContainer
                        else MaterialTheme.colorScheme.onPrimaryContainer,
                    )
                }
            }
        }
    }
}

/**
 * App-wide confirmation host, for prompts raised from somewhere that cannot draw a full-screen
 * overlay itself — a row inside a scrolling settings tab would clip the scrim to its own bounds
 * and scroll away with the list.
 *
 * Call [ask] from anywhere; [Host] (mounted once in WindowImpl, above every surface) renders it.
 */
object GlobalConfirm {
    data class Request(
        val title: String,
        val message: String,
        val confirmLabel: String?,
        val destructive: Boolean,
        val onConfirm: () -> Unit,
        /** Drawn between the message and the buttons, as [ConfirmOverlay]'s `extra`: a list to pick
         *  from, say. Anything focusable in it registers under the layer it is given. */
        val extra: (@Composable (layer: String) -> Unit)? = null,
        val alternative: Pair<String, () -> Unit>? = null,
        val onDismiss: (() -> Unit)? = null,
        val overGame: Boolean = false,
    )

    val pending = mutableStateOf<Request?>(null)

    /** A question asked over the game itself, with no menu up: it has the pad to itself. */
    val overGame: Boolean get() = pending.value?.overGame == true

    fun ask(
        title: String,
        message: String,
        confirmLabel: String? = null,
        destructive: Boolean = false,
        extra: (@Composable (layer: String) -> Unit)? = null,
        /** A second answer, as [ConfirmOverlay]'s. */
        alternative: Pair<String, () -> Unit>? = null,
        /** Runs when it is answered no: Cancel, B, Back or a tap outside. */
        onDismiss: (() -> Unit)? = null,
        /** Asked over the running game, see [GlobalConfirm.overGame]. */
        overGame: Boolean = false,
        onConfirm: () -> Unit,
    ) {
        val second = alternative?.let { (label, onPick) -> label to { pending.value = null; onPick() } }
        pending.value = Request(title, message, confirmLabel, destructive, onConfirm, extra, second, onDismiss, overGame)
    }

    fun dismiss() {
        pending.value = null
    }

    /** Answer it no. */
    fun decline() {
        val request = pending.value ?: return
        pending.value = null
        request.onDismiss?.invoke()
    }

    /** Take a question over the game away unanswered: a menu is taking its place, or the game ended. */
    fun dropOverGame() {
        if (overGame) pending.value = null
    }

    @Composable
    fun Host() {
        val request = pending.value ?: return
        // Raised from the XMB (a settings list, say): asked in the XMB's own dialog.
        val xmb = com.armsx2.ui.xmb.XmbDialogs.target()
        if (xmb != null && request.extra == null) {
            val ok = request.confirmLabel ?: str("action.ok")
            val cancel = str("action.cancel")
            androidx.compose.runtime.LaunchedEffect(request) {
                com.armsx2.ui.xmb.XmbDialogs.ask(
                    xmb, request.title, request.message, ok, cancel,
                    onConfirm = {
                        pending.value = null
                        request.onConfirm()
                    },
                    onDismiss = ::decline,
                    alternative = request.alternative,
                )
            }
            return
        }
        ConfirmOverlay(
            title = request.title,
            message = request.message,
            confirmLabel = request.confirmLabel ?: str("action.ok"),
            destructive = request.destructive,
            idPrefix = "global",
            onConfirm = {
                // Clear FIRST: the action may restart the process, and a surviving request would
                // otherwise re-prompt on the next launch.
                pending.value = null
                request.onConfirm()
            },
            onDismiss = ::decline,
            extra = request.extra,
            alternative = request.alternative,
        )
    }
}

/**
 * Runs [save] straight away, or after a question when something is [taken] under [name] already:
 * saving a profile under a name in use replaces what it held.
 */
internal fun askBeforeReplacing(name: String, taken: Boolean, save: () -> Unit) {
    if (!taken) return save()
    GlobalConfirm.ask(
        title = com.armsx2.i18n.I18n.get("save.replace.title").replace("%s", name.trim()),
        message = com.armsx2.i18n.I18n.get("save.replace.body"),
        confirmLabel = com.armsx2.i18n.I18n.get("action.replace"),
        destructive = true,
        onConfirm = save,
    )
}

@Composable
internal fun ConfirmButton(
    label: String,
    id: String,
    layer: String,
    onClick: () -> Unit,
    container: Color,
    content: Color,
) {
    Surface(
        onClick = onClick,
        modifier = Modifier.controllerFocusable(
            controllerId = id,
            shape = RoundedCornerShape(14.dp),
            onConfirm = onClick,
            layer = layer,
        ),
        shape = RoundedCornerShape(14.dp),
        color = container,
    ) {
        Text(
            label,
            modifier = Modifier.padding(horizontal = 18.dp, vertical = 10.dp),
            style = MaterialTheme.typography.labelLarge,
            color = content,
        )
    }
}
