package com.armsx2.ui.settings

import android.widget.Toast
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.armsx2.GameInfo
import com.armsx2.i18n.I18n
import com.armsx2.i18n.str
import com.armsx3.ArcadeControls
import com.armsx3.ArcadeGames
import com.armsx3.AutoFire
import com.armsx3.PlayerName
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * A Namco arcade game's own settings: its buttons (the arcade games read the pad through the I/O
 * board, so their buttons live in usio*.yml, not in the pad profile), Always fire for the gun
 * games, and the name on the built-in card for Dragon Ball and Gundam. Shown only in an arcade
 * game's settings; the XMB lists the same rows.
 *
 * Arcade support ported from cAmSX3 by Psy3d (https://github.com/Psy3d/cAmSX3).
 */
@Composable
fun ArcadeTab(scopeGame: GameInfo?) {
    val game = scopeGame ?: com.armsx2.runtime.MainActivityRuntime.currentGame.value
    val id = ArcadeGames.id(game) ?: return
    val controls = ArcadeControls.game(id) ?: return
    val context = LocalContext.current
    // Recompose on every change.
    @Suppress("UNUSED_VARIABLE") val revision = ArcadeControls.revision.intValue
    @Suppress("UNUSED_VARIABLE") val fireRevision = AutoFire.revision.intValue

    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        if (AutoFire.supports(id)) {
            ToggleRow(
                label = str("arcade.autoFire.label"),
                value = AutoFire.enabled(id),
                description = str("arcade.autoFire.description"),
                notDefault = AutoFire.enabled(id),
                onChange = { AutoFire.set(id, it) },
            )
        }
        if (PlayerName.supports(id) && game != null) {
            CardNameRow(game, id)
        }

        val options = ArcadeControls.BUTTONS
        // One row per control. A player 2 row's default is player 1's choice, so it says so.
        val rows: @Composable (List<ArcadeControls.Action>, String) -> Unit = { actions, defaultText ->
            actions.forEach { action ->
                val current = ArcadeControls.override(id, action.key)
                val shipped = ArcadeControls.shippedLabel(context, id, action)
                val index = if (current == null) 0 else options.indexOfFirst { it.first == current } + 1
                androidx.compose.runtime.key(id, action.key) {
                    SegmentedRow(
                        label = action.label,
                        options = listOf(defaultText.format(shipped)) + options.map { ArcadeControls.label(it.first) },
                        selectedIndex = index,
                        notDefault = current != null,
                        // Player 1's and player 2's rows share labels.
                        controllerKey = "arcade:${action.key}",
                        onChange = { i ->
                            ArcadeControls.set(id, action.key, if (i == 0) null else options[i - 1].first)
                        },
                    )
                }
            }
        }
        val player2 = ArcadeControls.player2(controls)
        // Razing Storm has one gun: its second USIO player is the pedal.
        val twoGuns = AutoFire.supports(id) && !id.equals("RZST00000", ignoreCase = true)

        CollapsibleSection(
            str(if (player2.isEmpty()) "arcade.controls.title" else "arcade.controls.player1"),
            initiallyExpanded = true,
        ) {
            HelpText(str("arcade.controls.help"))
            // The gun games: a second controller is player 2's gun, laid out like player 1's.
            if (twoGuns) HelpText(str("arcade.controls.gunHelp"))
            rows(controls.actions, str("arcade.controls.default"))
            if (player2.isEmpty()) ResetLayout(id)
        }
        if (player2.isNotEmpty()) {
            CollapsibleSection(str("arcade.controls.player2"), initiallyExpanded = false) {
                HelpText(str("arcade.controls.p2Help"))
                rows(player2, str("arcade.controls.default"))
                ResetLayout(id)
            }
        }
    }
}

/** Back to the shipped layout, for every player; shown once there is something to reset. */
@Composable
private fun ResetLayout(id: String) {
    @Suppress("UNUSED_VARIABLE") val revision = ArcadeControls.revision.intValue
    if (!ArcadeControls.hasOverrides(id)) return
    val reset = { ArcadeControls.reset(id) }
    Surface(
        onClick = reset,
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 8.dp)
            .controllerFocusable("arcade.controls.reset", RoundedCornerShape(22.dp), onConfirm = reset),
        shape = RoundedCornerShape(22.dp),
        color = MaterialTheme.colorScheme.primary.copy(alpha = 0.12f),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.6f)),
    ) {
        Text(
            str("arcade.controls.reset"),
            color = MaterialTheme.colorScheme.primary,
            fontSize = 17.sp,
            fontWeight = FontWeight.SemiBold,
            modifier = Modifier.padding(horizontal = 18.dp, vertical = 16.dp),
        )
    }
}

/** Saves [name] as the card name off the main thread and says how it went. */
private fun saveCardName(context: android.content.Context, game: GameInfo, name: String, done: (Result<String>) -> Unit = {}) {
    val app = context.applicationContext
    kotlinx.coroutines.CoroutineScope(Dispatchers.Main).launch {
        val r = withContext(Dispatchers.IO) { PlayerName.write(app, game, name) }
        r.onSuccess {
            Toast.makeText(app, I18n.get("arcade.cardName.saved").format(it), Toast.LENGTH_LONG).show()
        }.onFailure {
            Toast.makeText(app, it.message ?: I18n.get("arcade.cardName.saveFailed"), Toast.LENGTH_LONG).show()
        }
        done(r)
    }
}

/**
 * The name on the built-in card. The XMB types it on the pad keyboard; the settings screen in a
 * dialog. Either way the game file is only read.
 */
@Composable
private fun CardNameRow(game: GameInfo, id: String) {
    val context = LocalContext.current
    val label = str("arcade.cardName.label")
    val description = str("arcade.cardName.description")
    var saved by remember(id) { mutableStateOf(PlayerName.savedName(context, id)) }

    com.armsx2.ui.xmb.LocalXmbCollector.current?.let { c ->
        com.armsx2.ui.xmb.XmbCollected(
            c,
            com.armsx2.ui.xmb.XmbNode.Action("xmb.arcade.cardName", label, c.icon, "$saved   $description") {
                com.armsx2.ui.xmb.XmbKeyboard.ask(label, saved) { typed ->
                    if (typed.isNotBlank() && typed != saved) saveCardName(context, game, typed) { r -> r.onSuccess { saved = it } }
                }
            },
        )
        return
    }

    var editing by remember { mutableStateOf(false) }
    val open = { editing = true }
    if (editing) CardNameDialog(game, id, onSaved = { saved = it }, onClose = { editing = false })

    Column(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(rowAura())
            .clickable(onClick = open)
            .controllerFocusable("arcade.cardName.label", onConfirm = open)
            .padding(horizontal = 6.dp, vertical = 8.dp),
    ) {
        Text(label, color = MaterialTheme.colorScheme.onSurface, fontSize = 17.sp, fontWeight = FontWeight.SemiBold)
        Text(saved, color = MaterialTheme.colorScheme.primary, fontSize = 15.sp, modifier = Modifier.padding(top = 2.dp))
        Text(description, color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 12.sp, modifier = Modifier.padding(top = 3.dp))
    }
}

@Composable
private fun CardNameDialog(game: GameInfo, id: String, onSaved: (String) -> Unit, onClose: () -> Unit) {
    val context = LocalContext.current
    var status by remember { mutableStateOf<PlayerName.Status?>(null) }
    var text by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(true) }
    var error by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(game) {
        val s = withContext(Dispatchers.IO) { PlayerName.inspect(context.applicationContext, game) }
        status = s
        if (s is PlayerName.Status.Ready) text = s.name
        busy = false
    }

    fun save(name: String) {
        if (busy || status !is PlayerName.Status.Ready) return
        busy = true
        error = null
        saveCardName(context, game, name) { r ->
            busy = false
            r.onSuccess { onSaved(it); onClose() }.onFailure { error = it.message }
        }
    }

    AlertDialog(
        onDismissRequest = onClose,
        title = { Text(str("arcade.cardName.label")) },
        text = {
            Column {
                when (val s = status) {
                    null -> Text(str("arcade.cardName.reading"), color = MaterialTheme.colorScheme.onSurfaceVariant)
                    is PlayerName.Status.Unavailable -> Text(s.why, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    is PlayerName.Status.Ready -> {
                        OutlinedTextField(
                            value = text,
                            onValueChange = { text = it.take(PlayerName.maxChars(id) * 2) },
                            singleLine = true,
                            readOnly = busy,
                            label = { Text(str("arcade.cardName.field")) },
                            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                            keyboardActions = KeyboardActions(onDone = { save(text) }),
                            modifier = Modifier.fillMaxWidth(),
                        )
                        Text(
                            PlayerName.rules(id),
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            fontSize = 12.sp,
                            modifier = Modifier.padding(top = 6.dp),
                        )
                    }
                }
                error?.let { Text(it, color = MaterialTheme.colorScheme.error, fontSize = 13.sp, modifier = Modifier.padding(top = 8.dp)) }
            }
        },
        confirmButton = {
            if (status is PlayerName.Status.Ready) {
                TextButton(onClick = { save(text) }, enabled = !busy) { Text(str("action.save")) }
            }
        },
        dismissButton = {
            Column(horizontalAlignment = androidx.compose.ui.Alignment.End) {
                if (status is PlayerName.Status.Ready) {
                    TextButton(onClick = { save(PlayerName.DEFAULT) }, enabled = !busy) {
                        Text(str("arcade.cardName.reset").format(PlayerName.DEFAULT))
                    }
                }
                TextButton(onClick = onClose) { Text(str("action.cancel")) }
            }
        },
    )
}
