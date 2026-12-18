package com.armsx2.update

import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.animateScrollBy
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.type
import com.armsx2.ui.common.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.withResumed
import com.armsx2.BuildConfig
import com.armsx2.i18n.str
import com.armsx2.runtime.MainActivityRuntime
import com.armsx2.ui.common.GlassPanel
import com.armsx2.ui.common.SettingSwitchRow
import com.armsx2.ui.settings.controllerFocusable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

/**
 * In-app updater for the GitHub release channel.
 *
 * Renders a "Check for updates" panel in the App settings tab: queries the ARMSX3 releases API,
 * compares the latest tag against the installed build, downloads the .apk asset with a progress
 * bar into externalCacheDir/updates/, and hands it to the system package installer through a
 * FileProvider. The user confirms the install; nothing is installed silently.
 *
 * A SELF-UPDATING APP IS A HARD PLAY-POLICY VIOLATION. ARMSX2 keeps this out of its Play bundle
 * with a src/github vs src/play flavor split plus a build script that fails closed if
 * REQUEST_INSTALL_PACKAGES appears in the bundle manifest. ARMSX3 has no Play build and no
 * flavors, so this lives in src/main behind BuildConfig.IN_APP_UPDATER instead. If ARMSX3 ever
 * gains a Play target, that split has to come first: move this file and the permission and the
 * provider into a github flavor, because the runtime flag alone does not stop the permission
 * shipping, and the permission is what Play rejects.
 */

private const val LATEST_URL = "https://api.github.com/repos/ARMSX2/ARMSX3/releases/latest"

private sealed interface UpdateState {
    data object Idle : UpdateState
    data object Checking : UpdateState
    data object UpToDate : UpdateState
    /** [apkId] is the release asset's id. An APK uploaded again under the same name keeps its URL
     *  but gets a new id, so a download kept from before is never taken for the replacement. */
    data class Available(val version: String, val notes: String, val apkUrl: String, val apkId: Long) : UpdateState
    data class Downloading(val pct: Int) : UpdateState
    data class Error(val msg: String) : UpdateState
}

@Composable
fun UpdaterEntry() {
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val scope = rememberCoroutineScope()
    var state by remember { mutableStateOf<UpdateState>(UpdateState.Idle) }
    // str() is @Composable, so resolve the strings the background check / onClick handlers need
    // here and capture them (they run outside composition).
    val checkFailedPrefix = str("update.checkFailed")
    val downloadFailedPrefix = str("update.downloadFailed")

    // In the XMB (the App tab composed for its lists): Check for Updates as an item, the answer in
    // the XMB's own dialog, and Check on Launch as a setting.
    com.armsx2.ui.xmb.LocalXmbCollector.current?.let { c ->
        val title = str("update.check")
        val current = "${str("update.currentVersion")}: ${BuildConfig.VERSION_NAME}"
        val checking = str("update.checking")
        val upToDate = str("update.upToDate")
        val available = str("update.available")
        val install = str("update.install")
        val cancel = str("action.cancel")
        val ok = str("action.ok")
        val notesUnavailable = str("update.notesUnavailable")
        val downloading = str("update.downloading")
        val onLaunch = str("update.checkOnLaunch")
        val onLaunchDesc = str("update.checkOnLaunch.desc")
        var checkOnLaunch by remember { mutableStateOf(MainActivityRuntime.prefs.getBoolean("update.checkOnLaunch", false)) }
        val sub = when (val s = state) {
            is UpdateState.Checking -> checking
            is UpdateState.Downloading -> "$downloading ${s.pct}%"
            is UpdateState.Error -> s.msg
            is UpdateState.UpToDate -> upToDate
            else -> current
        }
        com.armsx2.ui.xmb.XmbCollected(
            c,
            com.armsx2.ui.xmb.XmbNode.Action("xmb.update.check", title, c.icon, sub) {
                if (state is UpdateState.Checking || state is UpdateState.Downloading) return@Action
                scope.launch {
                    state = UpdateState.Checking
                    val result = checkForUpdate(checkFailedPrefix)
                    state = result
                    val xmb = com.armsx2.ui.xmb.XmbDialogs.target() ?: return@launch
                    when (result) {
                        // The new version as an XMB panel of its notes, pictures too (XmbUpdateOffer).
                        is UpdateState.Available -> offerInXmb(scope, context, lifecycle, result, downloadFailedPrefix) { state = it }
                        is UpdateState.UpToDate -> xmb.tell("$upToDate\n$current", ok)
                        is UpdateState.Error -> xmb.tell(result.msg, ok)
                        else -> {}
                    }
                }
            },
        )
        com.armsx2.ui.xmb.XmbCollected(
            c,
            com.armsx2.ui.xmb.XmbNode.Setting(
                "xmb.update.onLaunch", onLaunch, c.icon,
                com.armsx2.ui.xmb.XmbEditor.Toggle({ checkOnLaunch }) {
                    checkOnLaunch = it
                    MainActivityRuntime.prefs.edit().putBoolean("update.checkOnLaunch", it).apply()
                },
                { if (checkOnLaunch) c.on else c.off },
                onLaunchDesc,
            ),
        )
        return
    }

    GlassPanel(Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 6.dp)) {
        Column(Modifier.padding(4.dp)) {
            Text(str("update.title"), style = MaterialTheme.typography.titleMedium)
            Text(
                "${str("update.currentVersion")}: ${BuildConfig.VERSION_NAME}",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.height(8.dp))
            when (val s = state) {
                is UpdateState.Checking -> Row(verticalAlignment = Alignment.CenterVertically) {
                    CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
                    Spacer(Modifier.width(8.dp))
                    Text(str("update.checking"), style = MaterialTheme.typography.bodySmall)
                }
                is UpdateState.UpToDate -> Text(
                    str("update.upToDate"),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.primary,
                )
                is UpdateState.Error -> Text(
                    s.msg, style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
                is UpdateState.Downloading -> Column {
                    Text("${str("update.downloading")} ${s.pct}%", style = MaterialTheme.typography.bodySmall)
                    Spacer(Modifier.height(4.dp))
                    LinearProgressIndicator(
                        progress = { s.pct / 100f },
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                else -> {}
            }
            Spacer(Modifier.height(8.dp))
            // Extracted so the controller's confirm and the touch onClick share one action, and
            // the button joins the nav registry ("update.check") — the whole updater section was
            // touch-only before.
            val runCheck: () -> Unit = {
                scope.launch {
                    state = UpdateState.Checking
                    state = checkForUpdate(checkFailedPrefix)
                }
            }
            Button(
                enabled = state !is UpdateState.Checking && state !is UpdateState.Downloading,
                onClick = runCheck,
                modifier = Modifier.controllerFocusable("update.check", onConfirm = runCheck),
            ) { Text(str("update.check")) }

            // Opt-in: silently check GitHub for a newer release on every app launch (default off).
            var checkOnLaunch by remember {
                mutableStateOf(MainActivityRuntime.prefs.getBoolean("update.checkOnLaunch", false))
            }
            SettingSwitchRow(
                title = str("update.checkOnLaunch"),
                description = str("update.checkOnLaunch.desc"),
                checked = checkOnLaunch,
                onCheckedChange = {
                    checkOnLaunch = it
                    MainActivityRuntime.prefs.edit().putBoolean("update.checkOnLaunch", it).apply()
                },
            )
        }
    }

    (state as? UpdateState.Available)?.let { avail ->
        AlertDialog(
            onDismissRequest = { state = UpdateState.Idle },
            title = { Text("${str("update.available")}  ${avail.version}") },
            text = {
                UpdateNotes(avail.notes, 320.dp)
            },
            confirmButton = {
                TextButton(onClick = {
                    scope.launch {
                        // Before the connection opens, so the offer closes at once and a second
                        // press cannot start a second download into the same file.
                        state = UpdateState.Downloading(0)
                        try {
                            downloadAndInstall(context, lifecycle, avail) { pct -> state = UpdateState.Downloading(pct) }
                            state = UpdateState.Idle
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            state = UpdateState.Error("$downloadFailedPrefix: ${e.message}")
                        }
                    }
                }) { Text(str("update.install")) }
            },
            dismissButton = {
                TextButton(onClick = { state = UpdateState.Idle }) { Text(str("action.cancel")) }
            },
        )
    }
}

/**
 * Boot-time auto-check (github flavor only). Mounted once at the app root; when the "check on
 * launch" toggle is on, it runs a single silent GitHub check on start and pops the update prompt
 * ONLY if a newer release exists — no "up to date" popup, no noise on every boot. Reuses the exact
 * check/download/install path as the manual button.
 */
/**
 * The launch check, once per run and outside any window: TV mode opens ARMSX3 anew on the TV (and
 * again back on the handheld) and closes the window it started in, which would cancel a check
 * running in that window's composition, and a check in each new window would offer the update
 * again. The offer shows in whichever window is up. From ARMSX2.
 */
private object LaunchCheck {
    var started = false
    val state = mutableStateOf<UpdateState>(UpdateState.Idle)
    val scope = kotlinx.coroutines.MainScope()
}

@Composable
fun AutoUpdateGate() {
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val scope = rememberCoroutineScope()
    var state by LaunchCheck.state
    val checkFailedPrefix = str("update.checkFailed")
    val downloadFailedPrefix = str("update.downloadFailed")

    LaunchedEffect(Unit) {
        if (LaunchCheck.started) return@LaunchedEffect
        LaunchCheck.started = true
        if (MainActivityRuntime.prefs.getBoolean("update.checkOnLaunch", false)) {
            LaunchCheck.scope.launch {
                val result = checkForUpdate(checkFailedPrefix)
                if (result is UpdateState.Available) LaunchCheck.state.value = result  // stay silent on up-to-date / errors
            }
        }
    }

    val s = state
    // In XMB mode the offer is an XMB panel of the notes, their pictures too, not this dialog.
    if (com.armsx2.ui.xmb.XmbMode.active.value && s is UpdateState.Available) {
        LaunchedEffect(s) {
            offerInXmb(scope, context, lifecycle, s, str0("update.downloadFailed")) { }
            state = UpdateState.Idle
        }
        return
    }
    // A download that stopped says why, where the offer was.
    if (s is UpdateState.Error) {
        AlertDialog(
            onDismissRequest = { state = UpdateState.Idle },
            title = { Text(str("update.title")) },
            text = { Text(s.msg, style = MaterialTheme.typography.bodySmall) },
            confirmButton = { TextButton(onClick = { state = UpdateState.Idle }) { Text(str("action.ok")) } },
        )
    }
    if (s is UpdateState.Available || s is UpdateState.Downloading) {
        val avail = s as? UpdateState.Available
        AlertDialog(
            onDismissRequest = { if (state !is UpdateState.Downloading) state = UpdateState.Idle },
            title = {
                Text(
                    if (state is UpdateState.Downloading) str("update.downloading")
                    else "${str("update.available")}  ${avail?.version.orEmpty()}",
                )
            },
            text = {
                when (val cur = state) {
                    is UpdateState.Available -> UpdateNotes(cur.notes, 380.dp)
                    is UpdateState.Downloading -> Column {
                        Text("${cur.pct}%", style = MaterialTheme.typography.bodySmall)
                        Spacer(Modifier.height(6.dp))
                        LinearProgressIndicator(progress = { cur.pct / 100f }, modifier = Modifier.fillMaxWidth())
                    }
                    else -> {}
                }
            },
            confirmButton = {
                if (avail != null) {
                    TextButton(onClick = {
                        scope.launch {
                            // Before the connection opens: a second press cannot start a second
                            // download into the same file.
                            state = UpdateState.Downloading(0)
                            try {
                                downloadAndInstall(context, lifecycle, avail) { pct -> state = UpdateState.Downloading(pct) }
                                state = UpdateState.Idle
                            } catch (e: CancellationException) {
                                throw e
                            } catch (e: Exception) {
                                // Shown, not rethrown: an exception out of this launch closes the app.
                                state = UpdateState.Error("$downloadFailedPrefix: ${e.message}")
                            }
                        }
                    }) { Text(str("update.install")) }
                }
            },
            dismissButton = {
                if (state is UpdateState.Available) {
                    TextButton(onClick = { state = UpdateState.Idle }) { Text(str("update.later")) }
                }
            },
        )
    }
}

/**
 * [offer] in the XMB (XmbUpdateOffer): its notes with their pictures, Download and Install with
 * the download's progress under it, and Later. [onState] follows the download, for a caller that
 * shows it too.
 */
private fun offerInXmb(
    scope: kotlinx.coroutines.CoroutineScope,
    context: Context,
    lifecycle: Lifecycle,
    offer: UpdateState.Available,
    downloadFailedPrefix: String,
    onState: (UpdateState) -> Unit,
) {
    com.armsx2.ui.xmb.XmbUpdateOffer.show(
        com.armsx2.ui.xmb.XmbUpdateOffer.Offer(offer.version, offer.notes) {
            scope.launch {
                com.armsx2.ui.xmb.XmbUpdateOffer.error.value = null
                // Before the connection opens: the button reads Downloading 0% and a second press
                // cannot start a second download into the same file.
                com.armsx2.ui.xmb.XmbUpdateOffer.progress.value = 0
                onState(UpdateState.Downloading(0))
                try {
                    downloadAndInstall(context, lifecycle, offer) { pct ->
                        com.armsx2.ui.xmb.XmbUpdateOffer.progress.value = pct
                        onState(UpdateState.Downloading(pct))
                    }
                    onState(UpdateState.Idle)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    val message = "$downloadFailedPrefix: ${e.message}"
                    com.armsx2.ui.xmb.XmbUpdateOffer.error.value = message
                    onState(UpdateState.Error(message))
                } finally {
                    com.armsx2.ui.xmb.XmbUpdateOffer.progress.value = null
                }
            }
        },
    )
}

private fun str0(key: String) = com.armsx2.i18n.I18n.get(key)

private suspend fun checkForUpdate(checkFailedPrefix: String): UpdateState = withContext(Dispatchers.IO) {
    try {
        val obj = JSONObject(httpGet(LATEST_URL))
        val apk = pickApkAsset(obj) ?: return@withContext UpdateState.UpToDate
        val tag = obj.getString("tag_name")
        if (isNewer(tag, BuildConfig.VERSION_NAME)) {
            UpdateState.Available(tag, obj.optString("body", ""), apk.getString("browser_download_url"), apk.optLong("id"))
        } else {
            UpdateState.UpToDate
        }
    } catch (e: Exception) {
        UpdateState.Error("$checkFailedPrefix: ${e.message}")
    }
}

/**
 * Does this CPU have the ARMv8.2 features the a13/a15 builds are compiled with?
 *
 * Those two are built -march=armv8.2-a+dotprod+fp16, which is a hard floor: the instructions can
 * appear anywhere in the core and a device without them takes SIGILL rather than falling back.
 * Handing such a device the wrong APK is a crash on launch with no explanation, so this is
 * checked rather than inferred from the Android version -- a budget A53 part can and does ship
 * with Android 13.
 *
 * /proc/cpuinfo is the portable read here: HWCAP needs NDK glue, and this runs once.
 */
private val hasArmv8_2Features: Boolean by lazy {
    runCatching {
        val features = File("/proc/cpuinfo").useLines { lines ->
            lines.firstOrNull { it.startsWith("Features") }.orEmpty()
        }
        // asimddp = FEAT_DotProd, asimdhp = FEAT_FP16 (half-precision Advanced SIMD).
        features.contains("asimddp") && features.contains("asimdhp")
    }.getOrDefault(false)
}

/**
 * Best `.apk` asset for THIS device, or null if the release has none.
 *
 * Releases carry four APKs that are alternatives, not an upgrade path (see
 * android/build-variants.sh):
 *
 *   -a15-armv8.2-sdk35       API 35 + armv8.2   newest devices
 *   -a13-armv8.2-sdk33       API 33 + armv8.2   the standard build
 *   -a11-armv8.2-sdk29       API 29 + armv8.2   Android 10 and up
 *   -legacy-armv8.1-sdk29    API 29 + armv8.1   fallback, no dotprod/FP16 required
 *
 * Picking the first asset the API happens to list would hand everyone the same file -- and
 * alphabetically that is a11, which fails to install below Android 10 and faults outright on a
 * pre-8.2 core. So walk the preference order and take the best one the device can actually run,
 * falling back to any .apk so single-asset releases (everything before 0.7.2) still work.
 *
 * Both tests matter and neither implies the other. The SDK gate is what the installer would
 * enforce anyway; the ISA gate is not enforced by anything, because a budget A53 part ships with
 * a current Android and would take SIGILL on the first dotprod instruction. A device that passes
 * the SDK test but fails the ISA test correctly falls all the way to legacy.
 */
private fun pickApkAsset(release: JSONObject): JSONObject? {
    val assets = release.optJSONArray("assets") ?: return null

    val byName = buildMap {
        for (i in 0 until assets.length()) {
            val a = assets.getJSONObject(i)
            val name = a.getString("name")
            if (name.endsWith(".apk", ignoreCase = true)) put(name.lowercase(), a)
        }
    }
    if (byName.isEmpty()) return null

    val sdk = Build.VERSION.SDK_INT
    val preferred = buildList {
        // By variant and arch only, not the -sdkNN tail: that number follows the variant's minSdk,
        // and the legacy one never matched while this still asked for sdk26 (releases say sdk30).
        if (sdk >= 35 && hasArmv8_2Features) add("-a15-armv8.2-")
        if (sdk >= 33 && hasArmv8_2Features) add("-a13-armv8.2-")
        if (sdk >= 29 && hasArmv8_2Features) add("-a11-armv8.2-")
        add("-legacy-armv8.1-")

        // Pre-0.7.3 spellings, kept so an install from an older release still finds a variant
        // by name instead of dropping to "first asset wins" below. Ordered after the current
        // names so a release carrying both is read with the new scheme.
        if (sdk >= 35 && hasArmv8_2Features) add("-a15")
        if (sdk >= 33 && hasArmv8_2Features) add("-a13")
        add("-generic")
    }

    for (suffix in preferred) {
        byName.entries.firstOrNull { it.key.contains(suffix) }?.let { return it.value }
    }

    // No variant matched by name: an older single-APK release, or a naming change. Taking the
    // only asset is right for the former; for the latter a wrong guess beats offering nothing,
    // because the installer still refuses an APK whose minSdk this device fails.
    return byName.values.firstOrNull()
}


/** Semantic-version compare of the release tag vs the installed versionName. Non-numeric suffixes
 *  (e.g. the "2.6.4.3.r" tag) are dropped — only the leading dotted integers matter. */
private fun isNewer(remoteTag: String, installed: String): Boolean {
    fun parts(v: String) = v.trim().removePrefix("v").split('.', '-')
        .map { it.takeWhile(Char::isDigit) }.mapNotNull { it.toIntOrNull() }
    val r = parts(remoteTag); val i = parts(installed)
    for (k in 0 until maxOf(r.size, i.size)) {
        val a = r.getOrElse(k) { 0 }; val b = i.getOrElse(k) { 0 }
        if (a != b) return a > b
    }
    return false
}

private fun httpGet(url: String): String {
    val conn = URL(url).openConnection() as HttpURLConnection
    return try {
        conn.connectTimeout = 10_000
        conn.readTimeout = 15_000
        conn.setRequestProperty("Accept", "application/vnd.github+json")
        conn.setRequestProperty("User-Agent", "ARMSX3-Updater")
        conn.inputStream.bufferedReader().use { it.readText() }
    } finally {
        conn.disconnect()
    }
}

/** The release asset the APK in the updates folder came from (asset id, then URL). Written only once
 *  that APK is whole and removed before a download starts, so a download that stopped part way is
 *  never taken for a finished one. */
private const val KEY_DOWNLOADED_ASSET = "update.downloadedAsset"

private fun UpdateState.Available.assetKey() = "$apkId $apkUrl"

/**
 * Downloads the update and hands it to the system package installer, where the player confirms the
 * install. [lifecycle] is the caller's: the installer opens only while the app is on screen.
 */
private suspend fun downloadAndInstall(
    context: Context,
    lifecycle: Lifecycle,
    info: UpdateState.Available,
    onProgress: (Int) -> Unit,
) {
    val apk = withContext(Dispatchers.IO) {
        val prefs = MainActivityRuntime.prefs
        val dir = File(context.externalCacheDir, "updates").apply { mkdirs() }
        val out = File(dir, "armsx3-update.apk")
        // Downloaded already, for an install that was closed or never opened: install that one.
        if (out.isFile && prefs.getString(KEY_DOWNLOADED_ASSET, null) == info.assetKey()) return@withContext out
        prefs.edit().remove(KEY_DOWNLOADED_ASSET).commit()
        dir.listFiles()?.forEach { it.delete() }  // keep only the current download
        val conn = URL(info.apkUrl).openConnection() as HttpURLConnection
        try {
            conn.connectTimeout = 10_000
            conn.readTimeout = 30_000
            conn.setRequestProperty("User-Agent", "ARMSX3-Updater")
            val total = conn.contentLengthLong
            var read = 0L
            var lastPct = -1
            conn.inputStream.use { input ->
                out.outputStream().use { sink ->
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        sink.write(buf, 0, n)
                        read += n
                        if (total > 0) {
                            val pct = ((read * 100) / total).toInt()
                            if (pct != lastPct) {
                                lastPct = pct
                                withContext(Dispatchers.Main) { onProgress(pct) }
                            }
                        }
                    }
                }
            }
            if (total > 0 && read != total) throw IOException("$read of $total bytes")
        } finally {
            conn.disconnect()
        }
        prefs.edit().putString(KEY_DOWNLOADED_ASSET, info.assetKey()).commit()
        out
    }
    // Android drops an activity start from an app in the background without an error, so a download
    // that finished while the player was in another app waits here until they come back.
    lifecycle.withResumed {
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.updateprovider", apk)
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(intent)
    }
}

/**
 * Release notes as text to read: the GitHub release body is Markdown with HTML in it (screenshots
 * as <img> tags), which the dialogs showed as it was, link addresses and all. Ported from ARMSX2.
 */
internal fun readableNotes(raw: String): String = raw
    .replace(Regex("(?s)<!--.*?-->"), "")
    .replace(Regex("(?s)<[^>]*>"), "")
    .replace(Regex("!\\[[^\\]]*]\\([^)]*\\)"), "")
    .replace(Regex("\\[([^\\]]*)]\\([^)]*\\)"), "$1")
    .replace(Regex("(?m)^\\s*https?://\\S+\\s*$"), "")
    .replace(Regex("(?m)^#{1,6}\\s*"), "")
    .replace("**", "").replace("__", "")
    .replace(Regex("(?m)^\\s*[-*]\\s+"), "• ")
    .replace(Regex("[ \\t]+\\n"), "\n")
    .replace(Regex("\\n{3,}"), "\n\n")
    .trim()

/**
 * The release notes in an update offer as the News page shows them: text, and the pictures in
 * them. A controller reaches them with Up from the buttons and scrolls them with Up and Down;
 * Down at their end goes back to the buttons. From ARMSX2.
 */
@Composable
private fun UpdateNotes(notes: String, maxHeight: androidx.compose.ui.unit.Dp) {
    val scroll = rememberScrollState()
    val scope = rememberCoroutineScope()
    val blocks = remember(notes) { com.armsx2.News.blocksFrom(notes) }
    val none = str("update.notesUnavailable")
    Column(
        Modifier
            .heightIn(max = maxHeight)
            .onKeyEvent { e ->
                if (e.type != androidx.compose.ui.input.key.KeyEventType.KeyDown) return@onKeyEvent false
                val step = when (e.key) {
                    androidx.compose.ui.input.key.Key.DirectionDown -> 1
                    androidx.compose.ui.input.key.Key.DirectionUp -> -1
                    else -> return@onKeyEvent false
                }
                if ((step > 0 && !scroll.canScrollForward) || (step < 0 && !scroll.canScrollBackward)) return@onKeyEvent false
                scope.launch { scroll.animateScrollBy(step * 240f) }
                true
            }
            .focusable()
            .verticalScroll(scroll),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        if (blocks.isEmpty()) {
            Text(readableNotes(notes).ifBlank { none }, style = MaterialTheme.typography.bodySmall)
        }
        blocks.forEach { block ->
            when (block) {
                is com.armsx2.News.Block.Text -> readableNotes(block.text).takeIf { it.isNotBlank() }?.let {
                    Text(it, style = MaterialTheme.typography.bodySmall)
                }
                is com.armsx2.News.Block.Image -> com.armsx2.ui.news.NotePicture(block)
            }
        }
    }
}
