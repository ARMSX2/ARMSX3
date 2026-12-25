package com.armsx2.ui.settings

import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import com.armsx2.EmuState
import com.armsx2.GameSettingsFiles
import com.armsx2.config.GameSettingsTransfer
import com.armsx2.i18n.I18n
import com.armsx2.i18n.str
import com.armsx2.runtime.MainActivityRuntime
import com.armsx2.ui.common.GlobalConfirm
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal class GameSettingsTransferActions(val busy: Boolean, val export: () -> Unit, val import: () -> Unit)

/** Every game's own settings, patches and controls to and from one file ([GameSettingsTransfer]),
 *  beside the backup, which restores this same install whole. */
@Composable
internal fun GameSettingsTransferRows(backupBusy: Boolean) {
    val actions = rememberGameSettingsTransfer(null)
    val busy = backupBusy || actions.busy
    BackupActionRow("📤", "app.gameSettings.export", "app.gameSettings.export.desc", "", busy) { if (!busy) actions.export() }
    BackupActionRow("🎮", "app.gameSettings.import", "app.gameSettings.import.desc", "", busy) { if (!busy) actions.import() }
}

/** The export and the import, of every game or of [only]. An import says what it would store, and
 *  what it leaves out, before it stores anything. */
@Composable
internal fun rememberGameSettingsTransfer(only: String?): GameSettingsTransferActions {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf(false) }

    fun tell(message: String) = Toast.makeText(context, message, Toast.LENGTH_LONG).show()
    fun failed(e: Throwable) = I18n.get("app.gameSettings.failed").replace("%s", e.message ?: e.javaClass.simpleName)

    fun run(plan: GameSettingsTransfer.Plan, withGlobal: Boolean) {
        // Again here, in case a game started while the question was open.
        if (MainActivityRuntime.eState.value != EmuState.STOPPED) return tell(I18n.get("info.delete.stopFirst"))
        busy = true
        scope.launch {
            val result = withContext(Dispatchers.IO) { runCatching { GameSettingsFiles.apply(plan, withGlobal) } }
            busy = false
            // Also after a failure, which may have stored a part.
            GameSettingsFiles.refreshShownSettings()
            tell(result.fold({ I18n.get("app.gameSettings.imported") }, ::failed))
        }
    }

    val exporter = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        busy = true
        scope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching { GameSettingsFiles.export(context, only) { context.contentResolver.openOutputStream(uri, "wt") } }
            }
            busy = false
            tell(result.fold({ n ->
                if (n == 0) I18n.get("app.gameSettings.none") else I18n.get("app.gameSettings.exported").replace("%d", n.toString())
            }, ::failed))
        }
    }
    var plan by remember { mutableStateOf<GameSettingsTransfer.Plan?>(null) }
    val importer = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        busy = true
        scope.launch {
            val reading = withContext(Dispatchers.IO) { runCatching { GameSettingsFiles.read(context, uri, only) } }
            busy = false
            reading.fold({ r ->
                r.plan?.let { plan = it }
                r.problem?.let { tell(I18n.get(it.messageKey)) }
            }, { tell(failed(it)) })
        }
    }

    plan?.let { p ->
        val message = GameSettingsTransfer.describe(p, I18n::get, single = only != null)
        val title = str(if (only != null) "info.importSettings.title" else "app.gameSettings.importTitle")
        val withGlobal = p.global != null
        val confirm = str(if (withGlobal) "app.gameSettings.withGlobal" else "action.import")
        val gamesOnly = str("app.gameSettings.gamesOnly")
        androidx.compose.runtime.LaunchedEffect(p) {
            plan = null
            GlobalConfirm.ask(
                title = title,
                message = message,
                confirmLabel = confirm,
                alternative = if (withGlobal && p.games.isNotEmpty()) gamesOnly to { run(p, false) } else null,
            ) { run(p, withGlobal) }
        }
    }

    return GameSettingsTransferActions(
        busy,
        export = { if (!busy) exporter.launch(if (only != null) "$only-settings.json" else GameSettingsFiles.suggestedName()) },
        import = {
            if (MainActivityRuntime.eState.value != EmuState.STOPPED) tell(I18n.get("info.delete.stopFirst"))
            else if (!busy) importer.launch(arrayOf("application/json", "application/zip", "*/*"))
        },
    )
}
