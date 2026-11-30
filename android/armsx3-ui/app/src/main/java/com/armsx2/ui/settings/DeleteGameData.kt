package com.armsx2.ui.settings

import android.widget.Toast
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.armsx2.EmuState
import com.armsx2.cache.GameDataCleaner
import com.armsx2.cache.GameDataCleaner.Kind
import com.armsx2.cache.formatBytes
import com.armsx2.config.ConfigStore
import com.armsx2.data.library.GameLibraryRepository
import com.armsx2.i18n.I18n
import com.armsx2.i18n.str
import com.armsx2.runtime.MainActivityRuntime
import com.armsx2.ui.InGameOverlay
import com.armsx2.ui.xmb.XmbDialogs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * The Info tab's three deletes: install data, save data and ARMSX3 data (see GameDataCleaner).
 *
 * Every one asks first, with what will go and its size, and No is the answer a pad gets by
 * pressing confirm straight away: focused in the dialog here, and the XMB's question focuses its
 * dismiss option the same way. Nothing runs while a game is loaded, since it holds these files.
 */
@Composable
internal fun DeleteGameDataSection(serial: String, onDeleted: (Kind) -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val inXmb = com.armsx2.ui.xmb.LocalXmbCollector.current != null
    var asking by remember(serial) { mutableStateOf<GameDataCleaner.Plan?>(null) }
    var busy by remember(serial) { mutableStateOf(false) }

    val stopFirst = str("info.delete.stopFirst")
    val nothing = str("info.delete.nothing")
    val done = str("info.delete.done")
    val failed = str("info.delete.failed")
    val yes = str("xmb.yes")
    val no = str("xmb.no")

    val toast = { message: String -> Toast.makeText(context, message, Toast.LENGTH_SHORT).show() }
    val gameLoaded = { MainActivityRuntime.eState.value != EmuState.STOPPED }

    val run: (GameDataCleaner.Plan) -> Unit = run@{ plan ->
        // Again here, in case a game started while the question was open.
        if (gameLoaded()) return@run toast(stopFirst)
        busy = true
        scope.launch {
            val result = withContext(Dispatchers.IO) {
                GameDataCleaner.delete(context, plan).also {
                    // A game installed only on the hard drive leaves the library with its folder.
                    if (plan.kind == Kind.Install) GameLibraryRepository(context).invalidateCache()
                }
            }
            if (plan.settings) {
                GameDataCleaner.forgetSettings(context, plan.serial)
                // The settings screen holds this game's resolved settings; reload them, or the
                // next change made on another tab saves the forgotten values straight back.
                if (InGameOverlay.currentSerial.value == plan.serial) {
                    InGameOverlay.settingsState.value = ConfigStore.resolveForGame(plan.serial)
                }
            }
            busy = false
            toast(if (result.failed > 0) failed else done.format(formatBytes(result.freed)))
            onDeleted(plan.kind)
        }
    }

    val start: (Kind) -> Unit = start@{ kind ->
        if (busy) return@start
        if (gameLoaded()) return@start toast(stopFirst)
        busy = true
        scope.launch {
            val plan = withContext(Dispatchers.IO) { GameDataCleaner.plan(context, serial, kind) }
            busy = false
            when {
                plan.isEmpty -> toast(nothing)
                inXmb -> XmbDialogs.target()?.let { c ->
                    XmbDialogs.ask(c, question(plan), details(plan), yes, no, onConfirm = { run(plan) }, onDismiss = {})
                }
                else -> asking = plan
            }
        }
    }

    asking?.let { plan ->
        ConfirmDelete(plan, yes, no, onYes = { asking = null; run(plan) }, onNo = { asking = null })
    }

    Spacer(Modifier.height(14.dp))
    Text(str("info.delete.label"), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
    Spacer(Modifier.height(6.dp))
    FlowRow(
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        for ((kind, key) in listOf(
            Kind.Install to "info.delete.install",
            Kind.Saves to "info.delete.saves",
            Kind.Armsx3 to "info.delete.armsx3",
        )) {
            val go = { start(kind) }
            OutlinedButton(
                onClick = go,
                enabled = !busy,
                modifier = Modifier.controllerFocusable(key, onConfirm = go),
            ) { Text(str(key)) }
        }
    }
}

/** The question, with No focused: a pad user who presses confirm without reading keeps their data. */
@Composable
private fun ConfirmDelete(plan: GameDataCleaner.Plan, yes: String, no: String, onYes: () -> Unit, onNo: () -> Unit) {
    val noFocus = remember { FocusRequester() }
    LaunchedEffect(plan) {
        withFrameNanos { }
        runCatching { noFocus.requestFocus() }
    }
    AlertDialog(
        onDismissRequest = onNo,
        title = { Text(question(plan)) },
        text = {
            Column(Modifier.heightIn(max = 360.dp).verticalScroll(rememberScrollState())) {
                Text(body(plan), style = MaterialTheme.typography.bodyMedium)
                Spacer(Modifier.height(10.dp))
                for (item in plan.items.take(MAX_LINES)) {
                    Row(Modifier.fillMaxWidth().padding(vertical = 2.dp)) {
                        Text(
                            item.label,
                            modifier = Modifier.weight(1f),
                            style = MaterialTheme.typography.bodySmall,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                        item.bytes?.let {
                            Text(
                                formatBytes(it),
                                modifier = Modifier.padding(start = 12.dp),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
                if (plan.items.size > MAX_LINES) {
                    Text(
                        I18n.get("info.delete.more").format(plan.items.size - MAX_LINES),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                if (plan.bytes > 0) {
                    Spacer(Modifier.height(8.dp))
                    Text(
                        I18n.get("info.delete.total").format(formatBytes(plan.bytes)),
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.SemiBold,
                    )
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onYes) { Text(yes, color = MaterialTheme.colorScheme.error) }
        },
        dismissButton = {
            TextButton(onClick = onNo, modifier = Modifier.focusRequester(noFocus)) { Text(no) }
        },
    )
}

private const val MAX_LINES = 8

private fun question(plan: GameDataCleaner.Plan): String = I18n.get(
    when (plan.kind) {
        Kind.Install -> "info.delete.install.ask"
        Kind.Saves -> "info.delete.saves.ask"
        Kind.Armsx3 -> "info.delete.armsx3.ask"
    },
)

private fun body(plan: GameDataCleaner.Plan): String = I18n.get(
    when (plan.kind) {
        Kind.Install -> if (plan.uninstallsGame) "info.delete.install.bodyGame" else "info.delete.install.body"
        Kind.Saves -> "info.delete.saves.body"
        Kind.Armsx3 -> "info.delete.armsx3.body"
    },
)

/** The XMB's question has one block of text, so the list goes in it as lines. */
private fun details(plan: GameDataCleaner.Plan): String = buildList {
    add(body(plan))
    add("")
    plan.items.take(MAX_LINES).forEach { item ->
        add(item.bytes?.let { "${item.label}  ${formatBytes(it)}" } ?: item.label)
    }
    if (plan.items.size > MAX_LINES) add(I18n.get("info.delete.more").format(plan.items.size - MAX_LINES))
    if (plan.bytes > 0) add(I18n.get("info.delete.total").format(formatBytes(plan.bytes)))
}.joinToString("\n")
