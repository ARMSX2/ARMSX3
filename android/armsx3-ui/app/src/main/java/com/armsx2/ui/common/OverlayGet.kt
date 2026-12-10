package com.armsx2.ui.common

import android.content.Context
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.MutableIntState
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.platform.LocalContext
import com.armsx2.OverlayRepo
import com.armsx2.i18n.I18n
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Getting RetroArch overlays: libretro's catalog, importing files, importing a folder. One copy of
 * it for every place an overlay can be picked (Settings > Renderer, the pause menu's Graphics page,
 * and the XMB's Display Settings and in-game menu, which are built from those two), so trying a
 * bezel over a running game never means leaving it for All Settings first.
 *
 * [refresh] changes whenever a pack arrives, for the lists of what is imported to key on, and
 * [status] says how the last import or download went (empty when there is nothing to say).
 */
class OverlayGet internal constructor(
    private val context: Context,
    private val scope: CoroutineScope,
    private val files: ActivityResultLauncher<Array<String>>,
    private val folder: ActivityResultLauncher<Uri?>,
    val refresh: MutableIntState,
    val status: MutableState<String>,
    /** libretro's overlays, once fetched; null until then. */
    val catalog: MutableState<List<OverlayRepo.CatalogEntry>?>,
    val fetching: MutableState<Boolean>,
) {
    /** What is imported now. */
    fun entries(): List<OverlayRepo.Entry> = OverlayRepo.list(context)

    /**
     * Files: a .zip, an image, or a .cfg picked together with its images (one pick can't reach a
     * lone .cfg's siblings, which is why that has to be done in one go).
     */
    fun importFiles() = files.launch(arrayOf("application/zip", "image/*", "*/*"))

    /** A folder: the way that always works for a .cfg, since its artwork comes along with it. */
    fun importFolder() = folder.launch(null)

    /** Fetches libretro's list once; later calls keep what was fetched. */
    fun browse() {
        if (fetching.value || !catalog.value.isNullOrEmpty()) return
        fetching.value = true
        scope.launch {
            val list = withContext(Dispatchers.IO) { OverlayRepo.fetchCatalog() }
            catalog.value = list
            fetching.value = false
            if (list.isEmpty()) status.value = I18n.get("renderer.overlayArt.browseFailed")
        }
    }

    /** Downloads one pack from the catalog. */
    fun download(entry: OverlayRepo.CatalogEntry) {
        scope.launch {
            status.value = I18n.get("renderer.overlayArt.downloading").format(entry.name)
            val n = withContext(Dispatchers.IO) { OverlayRepo.downloadFromCatalog(context, entry) }
            refresh.intValue++
            status.value = if (n > 0) I18n.get("renderer.overlayArt.downloaded").format(entry.name)
            else I18n.get("renderer.overlayArt.importFailed")
        }
    }
}

@Composable
fun rememberOverlayGet(): OverlayGet {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val refresh = remember { mutableIntStateOf(0) }
    val status = remember { mutableStateOf("") }
    val catalog = remember { mutableStateOf<List<OverlayRepo.CatalogEntry>?>(null) }
    val fetching = remember { mutableStateOf(false) }
    val files = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (uris.isNullOrEmpty()) return@rememberLauncherForActivityResult
        var total = 0
        var sawCfg = false
        var sawImage = false
        uris.forEach { uri ->
            val name = runCatching {
                context.contentResolver.query(uri, null, null, null, null)?.use { c ->
                    val i = c.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME)
                    if (i >= 0 && c.moveToFirst()) c.getString(i) else null
                }
            }.getOrNull()
            if (name?.endsWith(".cfg", true) == true) sawCfg = true
            if (name?.substringAfterLast('.', "")?.lowercase() in setOf("png", "jpg", "jpeg", "webp")) sawImage = true
            total += OverlayRepo.importFrom(context, uri, name)
        }
        refresh.intValue++
        status.value = when {
            total <= 0 -> I18n.get("renderer.overlayArt.importFailed")
            // A cfg with no artwork alongside it still can't resolve: say so rather than leave the
            // list looking unchanged.
            sawCfg && !sawImage -> I18n.get("renderer.overlayArt.importCfgAlone")
            else -> I18n.get("renderer.overlayArt.imported").format(total)
        }
    }
    val folder = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        val n = OverlayRepo.importTree(context, uri)
        refresh.intValue++
        status.value = if (n > 0) I18n.get("renderer.overlayArt.imported").format(n)
        else I18n.get("renderer.overlayArt.importFailed")
    }
    return remember(context, scope, files, folder) {
        OverlayGet(context, scope, files, folder, refresh, status, catalog, fetching)
    }
}

/**
 * The ways to get an overlay as XMB items, for the XMB's Display Settings and its in-game menu:
 * libretro's list as a list of its own (Cross downloads one), then Import overlay files and Import
 * overlay folder. How an import or download went is said in the XMB's own message box.
 */
@Composable
fun XmbOverlayGetItems(get: OverlayGet, c: com.armsx2.ui.xmb.XmbCollector) {
    val ok = com.armsx2.i18n.str("action.ok")
    val browseTitle = com.armsx2.i18n.str("renderer.overlayArt.browse")
    val loading = com.armsx2.i18n.str("renderer.overlayArt.browsing")
    val failed = com.armsx2.i18n.str("renderer.overlayArt.browseFailed")
    androidx.compose.runtime.LaunchedEffect(get.status.value) {
        val m = get.status.value
        if (m.isEmpty()) return@LaunchedEffect
        com.armsx2.ui.xmb.XmbDialogs.target()?.tell(m, ok, error = false)
        get.status.value = ""
    }
    androidx.compose.foundation.layout.Column {
        com.armsx2.ui.xmb.XmbCollected(
            c,
            com.armsx2.ui.xmb.XmbNode.Folder(
                "overlay.browse", browseTitle, c.icon, live = true,
                host = { androidx.compose.runtime.LaunchedEffect(Unit) { get.browse() } },
            ) {
                val list = get.catalog.value
                when {
                    list == null || get.fetching.value -> listOf(com.armsx2.ui.xmb.XmbNode.Action("overlay.browse.loading", loading, c.icon) {})
                    list.isEmpty() -> listOf(com.armsx2.ui.xmb.XmbNode.Action("overlay.browse.failed", failed, c.icon) { get.browse() })
                    else -> list.map { e -> com.armsx2.ui.xmb.XmbNode.Action("overlay.dl.${e.path}", e.name, c.icon) { get.download(e) } }
                }
            },
        )
        com.armsx2.ui.xmb.XmbCollected(
            c,
            com.armsx2.ui.xmb.XmbNode.Action("overlay.importFiles", com.armsx2.i18n.str("renderer.overlayArt.import"), c.icon) { get.importFiles() },
        )
        com.armsx2.ui.xmb.XmbCollected(
            c,
            com.armsx2.ui.xmb.XmbNode.Action("overlay.importFolder", com.armsx2.i18n.str("renderer.overlayArt.importFolder"), c.icon) { get.importFolder() },
        )
    }
}
