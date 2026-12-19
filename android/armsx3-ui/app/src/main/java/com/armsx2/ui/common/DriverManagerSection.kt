package com.armsx2.ui.common

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.armsx2.CustomDriver
import com.armsx2.i18n.str
import com.armsx2.runtime.MainActivityRuntime
import com.armsx2.ui.InGameOverlay
import com.armsx2.ui.settings.controllerFocusable
import com.armsx2.ui.theme.Success
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Vulkan custom-driver manager: pick the system driver or an installed one, download
 * fresh builds from the bundled sources (K11MCH1 / MrPurple / StevenMXZ / crueter),
 * import a local .zip, or delete an installed driver. Self-contained (plain Material3)
 * so it drops into both the full Settings renderer tab and the in-game renderer pane.
 * Selecting a driver only takes effect on the next renderer init — the caller shows an
 * "Apply & Restart" affordance.
 */
@Composable
fun DriverManagerSection() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val installed = remember { mutableStateListOf<CustomDriver.InstalledDriver>() }
    val remote = CustomDriver.remote
    val loadingRemote = CustomDriver.remoteLoading
    var showRemote by remember { mutableStateOf(false) }
    var busyId by remember { mutableStateOf<String?>(null) }
    var message by remember { mutableStateOf<String?>(null) }
    // str() is @Composable, so resolve the messages the coroutines set up-front.
    val installedMsg = str("backend.driver.installed")
    val importErr = str("backend.driver.importError")
    val fetchErr = str("backend.driver.fetchError")
    val installedOkMsg = str("backend.driver.installedOk")
    val importFailedMsg = str("backend.driver.importFailed")
    val downloadFailedMsg = str("backend.driver.downloadFailed")
    // Which source groups are expanded in the online list (collapsed by default).
    val expandedSources = remember { mutableStateMapOf<String, Boolean>() }

    fun refreshInstalled() {
        installed.clear()
        installed.addAll(CustomDriver.listInstalled(context))
    }
    LaunchedEffect(Unit) { refreshInstalled() }

    val importLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) scope.launch {
            busyId = "import"; message = null
            val d = withContext(Dispatchers.IO) { CustomDriver.installFromUri(context, uri) }
            busyId = null
            if (d != null) { refreshInstalled(); selectDriver(d.id); message = "$installedOkMsg ${d.name}" }
            else message = importFailedMsg
        }
    }

    // In the XMB: the driver as an XMB list, with downloads as lists of their own and the outcome
    // in the XMB's dialog.
    com.armsx2.ui.xmb.LocalXmbCollector.current?.let { c ->
        XmbDriverNodes(
            c, installed, remote, loadingRemote,
            fetch = {
                CustomDriver.requestRemote()
            },
            download = { rd ->
                // the app-wide scope: this hidden list's own scope may be gone before the download ends
                CustomDriver.fetchScope.launch(Dispatchers.Main) {
                    val x = com.armsx2.ui.xmb.XmbDialogs.target()
                    busyId = rd.id
                    val d = withContext(Dispatchers.IO) { CustomDriver.download(context, rd) }
                    busyId = null
                    if (d != null) { refreshInstalled(); selectDriver(d.id) }
                    x?.tell(if (d != null) "$installedOkMsg ${d.name}" else downloadFailedMsg, str0("action.ok"))
                }
            },
            import = { importLauncher.launch(arrayOf("application/zip", "application/octet-stream", "*/*")) },
            delete = { driver ->
                val wasSelected = InGameOverlay.settingsState.value.customDriverId == driver.id
                CustomDriver.delete(driver)
                if (wasSelected) selectDriver(fallbackDriverId())
                refreshInstalled()
            },
            busyId = busyId,
        )
        return
    }

    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        SectionTitle(str("backend.gpuDriver.label"), str("backend.gpuDriver.description"))

        // Eden-style hint: the detected GPU and the best custom-driver source for it. Adreno
        // maps to a tuned Turnip pack; other vendors (Mali/Xclipse/PowerVR) run the built-in
        // system driver best. Probes the system GL_RENDERER once (cached).
        val gpuModel = remember { com.armsx2.GpuInfo.rendererName() }
        val gpuRec = remember(gpuModel) { com.armsx2.GpuInfo.recommendation(gpuModel) }
        Surface(
            shape = RoundedCornerShape(16.dp),
            color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(Modifier.padding(horizontal = 14.dp, vertical = 10.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(str("backend.driver.gpuModel"), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Text(gpuModel ?: str("backend.driver.gpuUnknown"), style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.primary)
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(str("backend.driver.recommended"), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Text(gpuRec?.sourceLabel ?: str("backend.driver.recommendSystem"), style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.primary)
                }
                gpuRec?.reason?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
            }
        }

        // Games that pin a driver of their own win over this one, silently. Global settings only:
        // say how many, and offer to put them all back on the global driver.
        if (InGameOverlay.settingsScope.value == com.armsx2.config.SettingsScope.Global) {
            val globalDriver = InGameOverlay.settingsState.value.customDriverId
            var ownDriverGames by remember(globalDriver) {
                mutableStateOf(runCatching { com.armsx2.config.ConfigStore.gamesWithOwnDriver() }.getOrDefault(0))
            }
            if (ownDriverGames > 0) {
                val resetDone = str("backend.driver.perGameResetDone")
                Surface(
                    shape = RoundedCornerShape(16.dp),
                    color = MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.35f),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(Modifier.padding(horizontal = 14.dp, vertical = 10.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(
                            str("backend.driver.perGameCount").format(ownDriverGames),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        androidx.compose.material3.TextButton(onClick = {
                            com.armsx2.config.ConfigStore.forgetPerGameDrivers()
                            ownDriverGames = 0
                            message = resetDone
                        }) { Text(str("backend.driver.perGameReset")) }
                    }
                }
            }
        }

        // Adreno (Turnip on kgsl) or Mali (community PanVK builds on Arm's kbase). Elsewhere no
        // driver pack has a kernel interface to drive, and the list would be a trap. Say so
        // rather than let an install look like it took effect.
        if (!com.armsx3.NativeApp.supportsCustomVulkanDriver()) {
            Surface(
                shape = RoundedCornerShape(16.dp),
                color = MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.35f),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(
                    "Custom Vulkan drivers need an Adreno or Mali GPU. This device will " +
                        "keep using its system driver.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                )
            }
        }

        if (showSystemDriver(installed)) DriverRow(
            controllerId = "driver.system",
            title = str("backend.driver.systemVulkan"),
            subtitle = str("renderer.orientation.device"),
            selected = InGameOverlay.settingsState.value.customDriverId.isBlank(),
            onClick = { selectDriver(null) },
        )
        installed.forEach { driver ->
            DriverRow(
                controllerId = "driver.${driver.id}",
                title = driver.name,
                subtitle = listOf(driver.vendor, driver.version).filter(String::isNotBlank).joinToString(" · ")
                    .ifBlank { str("backend.driver.installed") },
                selected = InGameOverlay.settingsState.value.customDriverId == driver.id,
                onClick = { selectDriver(driver.id) },
                onDelete = if (isBuiltIn(driver)) null else ({
                    val wasSelected = InGameOverlay.settingsState.value.customDriverId == driver.id
                    CustomDriver.delete(driver)
                    if (wasSelected) selectDriver(fallbackDriverId())
                    refreshInstalled()
                }),
            )
        }

        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(
                shape = RoundedCornerShape(13.dp),
                modifier = Modifier.controllerFocusable(
                    "driver.toggleDownloads",
                    RoundedCornerShape(13.dp),
                    onConfirm = {
                        showRemote = !showRemote
                        if (showRemote) CustomDriver.requestRemote()
                    },
                ),
                onClick = {
                    showRemote = !showRemote
                    if (showRemote) CustomDriver.requestRemote()
                },
            ) { Text(if (showRemote) str("backend.driver.hideDownloads") else str("backend.driver.download")) }
            OutlinedButton(
                shape = RoundedCornerShape(13.dp),
                modifier = Modifier.controllerFocusable(
                    "driver.import",
                    RoundedCornerShape(13.dp),
                    onConfirm = { importLauncher.launch(arrayOf("application/zip", "application/octet-stream", "*/*")) },
                ),
                onClick = { importLauncher.launch(arrayOf("application/zip", "application/octet-stream", "*/*")) },
            ) { Text(str("backend.driver.import")) }
        }

        if (showRemote) {
            when {
                loadingRemote -> Row(verticalAlignment = Alignment.CenterVertically) {
                    CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                    Spacer8()
                    Text(str("backend.driver.fetching"), color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                remote.isNullOrEmpty() -> Text(str("backend.driver.none"), color = MaterialTheme.colorScheme.onSurfaceVariant)
                // Group the online drivers by source (K11MCH1 / MrPurple / StevenMXZ /
                // crueter…), each an expandable, controller-navigable section.
                else -> remote!!.groupBy { it.source }.forEach { (source, drivers) ->
                    val expanded = expandedSources[source] ?: false
                    DriverSourceGroup(
                        source = source,
                        count = drivers.size,
                        expanded = expanded,
                        onToggle = { expandedSources[source] = !expanded },
                    ) {
                        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            drivers.forEach { rd ->
                                RemoteDriverRow(
                                    controllerId = "driver.remote.${rd.id}",
                                    title = rd.title.ifBlank { rd.assetName },
                                    subtitle = listOf(rd.source, rd.tagName).filter(String::isNotBlank).joinToString(" · "),
                                    busy = busyId == rd.id,
                                    onDownload = {
                                        scope.launch {
                                            busyId = rd.id; message = null
                                            val d = withContext(Dispatchers.IO) { CustomDriver.download(context, rd) }
                                            busyId = null
                                            if (d != null) { refreshInstalled(); selectDriver(d.id); message = "$installedOkMsg ${d.name}" }
                                            else message = downloadFailedMsg
                                        }
                                    },
                                )
                            }
                        }
                    }
                }
            }
        }

        if (busyId == "import") Text(str("backend.driver.installing"), color = MaterialTheme.colorScheme.onSurfaceVariant)
        message?.let { Text(it, color = MaterialTheme.colorScheme.primary) }

        // Only an installed driver reads these, so they appear once there is one.
        if (installed.isNotEmpty()) TurnipOptions()
    }
}

/**
 * Turnip's environment options, after Eden's Freedreno settings page: the UBWC flag hint some
 * recent builds need, and free NAME=value lines for anything else. Global rather than per game,
 * since they describe the device's driver, not a title. Applied by [CustomDriver.applyDriverEnv]
 * at the next game start. Ported from ARMSX2.
 */
@Composable
private fun TurnipOptions() {
    var ubwcHint by remember { mutableStateOf(CustomDriver.ubwcFlagHint()) }
    var envText by remember { mutableStateOf(CustomDriver.driverEnvText()) }
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        SectionTitle(str("backend.turnip.label"), str("backend.turnip.description"))
        SettingSwitchRow(
            title = str("backend.turnip.ubwcHint"),
            description = str("backend.turnip.ubwcHint.desc"),
            checked = ubwcHint,
            onCheckedChange = { ubwcHint = it; CustomDriver.setUbwcFlagHint(it) },
        )
        OutlinedTextField(
            value = envText,
            onValueChange = { envText = it; CustomDriver.setDriverEnvText(it) },
            label = { Text(str("backend.turnip.env")) },
            placeholder = { Text("TU_DEBUG=sysmem") },
            supportingText = { Text(str("backend.turnip.env.desc")) },
            minLines = 2,
            modifier = Modifier.fillMaxWidth(),
        )
    }
}

/**
 * OpenGL "custom driver" picker — the GL analogue of the Vulkan [DriverManagerSection].
 * The one option is ANGLE (Google's GLES-on-Vulkan translator), which fixes the OpenGL
 * renderer on devices whose native GL driver is weak or buggy (most non-Adreno GPUs —
 * Mali / Xclipse / PowerVR). Selecting toggles EmuCore/GS/AndroidUseAngleOpenGL; it
 * takes effect on the next renderer init (the caller shows an Apply & Restart button).
 * Shown in place of the Vulkan driver list when the OpenGL renderer is selected, so the
 * driver picker always matches the chosen graphics API. Presentation only — the caller
 * wires [useAngle]/[onSelect] to its own settings tier (global or per-game).
 */
@Composable
fun AngleDriverSection(useAngle: Boolean, onSelect: (Boolean) -> Unit) {
    // In the XMB: the system's OpenGL ES or ANGLE, as a choice.
    com.armsx2.ui.xmb.LocalXmbCollector.current?.let { c ->
        val labels = listOf(str("backend.driver.systemGl"), "ANGLE")
        com.armsx2.ui.xmb.XmbCollected(
            c,
            com.armsx2.ui.xmb.XmbNode.Setting(
                "xmb.gldriver", str("backend.glDriver.label"), c.icon,
                com.armsx2.ui.xmb.XmbEditor.Choice(labels, { if (useAngle) 1 else 0 }) { onSelect(it == 1) },
                { labels[if (useAngle) 1 else 0] },
                str("backend.glDriver.description"),
            ),
        )
        return
    }
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        SectionTitle(str("backend.glDriver.label"), str("backend.glDriver.description"))
        DriverRow(
            controllerId = "gldriver.system",
            title = str("backend.driver.systemGl"),
            subtitle = str("renderer.orientation.device"),
            selected = !useAngle,
            onClick = { onSelect(false) },
        )
        DriverRow(
            controllerId = "gldriver.angle",
            title = "ANGLE",
            subtitle = str("backend.driver.angleSubtitle"),
            selected = useAngle,
            onClick = { onSelect(true) },
        )
    }
}

@Composable
private fun DriverSourceGroup(
    source: String,
    count: Int,
    expanded: Boolean,
    onToggle: () -> Unit,
    content: @Composable () -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Surface(
            onClick = onToggle,
            modifier = Modifier.fillMaxWidth()
                .controllerFocusable("driver.group.$source", RoundedCornerShape(14.dp), onConfirm = onToggle),
            shape = RoundedCornerShape(14.dp),
            color = MaterialTheme.colorScheme.surfaceVariant,
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.4f)),
        ) {
            Row(Modifier.padding(horizontal = 14.dp, vertical = 11.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(if (expanded) "▾" else "▸", color = MaterialTheme.colorScheme.primary)
                Spacer(Modifier.width(10.dp))
                Text(source, style = MaterialTheme.typography.titleSmall, modifier = Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text("$count", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        if (expanded) content()
    }
}

@Composable
private fun DriverRow(
    controllerId: String,
    title: String,
    subtitle: String,
    selected: Boolean,
    onClick: () -> Unit,
    onDelete: (() -> Unit)? = null,
) {
    Surface(
        onClick = onClick,
        modifier = Modifier.fillMaxWidth().controllerFocusable(controllerId, RoundedCornerShape(16.dp), onConfirm = onClick),
        shape = RoundedCornerShape(16.dp),
        color = if (selected) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceVariant,
        border = BorderStroke(1.dp, if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outline.copy(alpha = 0.45f)),
    ) {
        Row(Modifier.padding(13.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Column(Modifier.weight(1f)) {
                Text(title, style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(subtitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            if (selected) StatusChip(str("backend.driver.active"), Success)
            if (onDelete != null) TextButton(onClick = onDelete, modifier = Modifier.controllerFocusable("$controllerId.delete", onConfirm = onDelete)) { Text(str("action.delete"), color = MaterialTheme.colorScheme.error) }
        }
    }
}

@Composable
private fun RemoteDriverRow(controllerId: String, title: String, subtitle: String, busy: Boolean, onDownload: () -> Unit) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.42f)),
    ) {
        Row(Modifier.padding(13.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Column(Modifier.weight(1f)) {
                Text(title, style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                if (subtitle.isNotBlank()) Text(subtitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            if (busy) CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
            else OutlinedButton(onClick = onDownload, shape = RoundedCornerShape(12.dp), modifier = Modifier.controllerFocusable(controllerId, RoundedCornerShape(12.dp), onConfirm = onDownload)) { Text(str("backend.driver.get")) }
        }
    }
}

@Composable
private fun Spacer8() = androidx.compose.foundation.layout.Spacer(Modifier.width(10.dp))

private fun selectDriver(id: String?) {
    // UI mirror for the pre-launch baseline; the real driver load happens at the next
    // renderer (re)start via applyRendererPrefs. Persist scope-aware (per-game when the
    // settings scope is Game) so a title can pin the driver it needs.
    MainActivityRuntime.customDriverId.value = id
    InGameOverlay.saveSettings(InGameOverlay.settingsState.value.copy(customDriverId = id ?: ""))
}

private fun str0(key: String) = com.armsx2.i18n.I18n.get(key)

/**
 * Whether the picker offers the system driver. Not on the Adreno parts the built-in ARMSX2 Turnip
 * drives once it is installed: Qualcomm's driver is where the out-of-memory kills and most of the
 * driver bug reports came from, and ARMSX3 is built and tested against Turnip. Still listed while
 * it is the one selected (globally or for this game), so a player can see why and move off it.
 * If Turnip ever fails to load, the system driver still takes over at boot and says so.
 */
/** The built-in ARMSX2 Turnip on a GPU it drives: the default, so it cannot be deleted. */
private fun isBuiltIn(driver: CustomDriver.InstalledDriver): Boolean =
    driver.id == CustomDriver.bundledId && CustomDriver.bundledApplies()

/** What a deleted selected driver falls back to: the built-in Turnip where it applies. */
private fun fallbackDriverId(): String? =
    CustomDriver.bundledId.takeIf { CustomDriver.bundledApplies() }

private fun showSystemDriver(installed: List<CustomDriver.InstalledDriver>): Boolean =
    InGameOverlay.settingsState.value.customDriverId.isBlank() ||
        !CustomDriver.bundledApplies() ||
        installed.none { it.id == CustomDriver.bundledId }

/**
 * The Vulkan driver in the XMB: GPU Driver as a choice of the system's and every installed one
 * (Triangle on an installed one deletes it), Download Drivers by source, Import, and Turnip's
 * options once a custom driver is installed.
 */
@Composable
private fun XmbDriverNodes(
    c: com.armsx2.ui.xmb.XmbCollector,
    installed: List<CustomDriver.InstalledDriver>,
    remote: List<CustomDriver.RemoteDriver>?,
    loading: Boolean,
    fetch: () -> Unit,
    download: (CustomDriver.RemoteDriver) -> Unit,
    import: () -> Unit,
    delete: (CustomDriver.InstalledDriver) -> Unit,
    busyId: String?,
) {
    val title = str("backend.gpuDriver.label")
    val desc = str("backend.gpuDriver.description")
    val system = str("backend.driver.systemVulkan")
    val downloadTitle = str("backend.driver.download")
    val importTitle = str("backend.driver.import")
    val fetching = str("backend.driver.fetching")
    val none = str("backend.driver.none")
    val installing = str("backend.driver.installing")
    val deleteTitle = str("action.delete")
    val gpuModel = remember { com.armsx2.GpuInfo.rendererName() }
    val gpuRec = remember(gpuModel) { com.armsx2.GpuInfo.recommendation(gpuModel) }
    val recommended = "${str("backend.driver.gpuModel")} ${gpuModel ?: str("backend.driver.gpuUnknown")}   " +
        "${str("backend.driver.recommended")} ${gpuRec?.sourceLabel ?: str("backend.driver.recommendSystem")}"
    val withSystem = showSystemDriver(installed)
    val labels = (if (withSystem) listOf(system) else emptyList()) + installed.map { it.name }
    val ids = (if (withSystem) listOf("") else emptyList()) + installed.map { it.id }
    val selected = { ids.indexOf(InGameOverlay.settingsState.value.customDriverId).coerceAtLeast(0) }
    com.armsx2.ui.xmb.XmbCollected(
        c,
        com.armsx2.ui.xmb.XmbNode.Setting(
            "xmb.driver", title, c.icon,
            com.armsx2.ui.xmb.XmbEditor.Choice(labels, selected) { i -> selectDriver(ids.getOrNull(i)?.ifBlank { null }) },
            { labels.getOrElse(selected()) { system } },
            "$recommended   $desc",
        ),
    )
    if (InGameOverlay.settingsScope.value == com.armsx2.config.SettingsScope.Global) {
        val ownDriverGames = remember(InGameOverlay.settingsState.value.customDriverId) {
            runCatching { com.armsx2.config.ConfigStore.gamesWithOwnDriver() }.getOrDefault(0)
        }
        if (ownDriverGames > 0) {
            val resetTitle = str("backend.driver.perGameReset")
            val countText = str("backend.driver.perGameCount").format(ownDriverGames)
            com.armsx2.ui.xmb.XmbCollected(
                c,
                com.armsx2.ui.xmb.XmbNode.Action("xmb.driver.perGameReset", resetTitle, c.icon, countText) {
                    com.armsx2.ui.xmb.XmbDialogs.target()?.let { x ->
                        com.armsx2.ui.xmb.XmbDialogs.ask(x, resetTitle, countText, resetTitle, str0("action.cancel"), {
                            com.armsx2.config.ConfigStore.forgetPerGameDrivers()
                        }, {})
                    }
                },
            )
        }
    }
    val deletable = installed.filterNot(::isBuiltIn)
    if (deletable.isNotEmpty()) {
        com.armsx2.ui.xmb.XmbCollected(
            c,
            com.armsx2.ui.xmb.XmbNode.Folder("xmb.driver.installed", deleteTitle, c.icon, deletable.joinToString { it.name }) {
                deletable.map { d ->
                    com.armsx2.ui.xmb.XmbNode.Action("xmb.driver.del.${d.id}", d.name, c.icon, listOf(d.vendor, d.version).filter(String::isNotBlank).joinToString(" \u00B7 ")) {
                        com.armsx2.ui.xmb.XmbDialogs.target()?.let { x ->
                            com.armsx2.ui.xmb.XmbDialogs.ask(x, deleteTitle, d.name, deleteTitle, str0("action.cancel"), { delete(d) }, {})
                        }
                    }
                }
            },
        )
    }
    com.armsx2.ui.xmb.XmbCollected(
        c,
        com.armsx2.ui.xmb.XmbNode.Folder(
            "xmb.driver.download", downloadTitle, c.icon, if (busyId != null) installing else null, live = true,
            host = { androidx.compose.runtime.LaunchedEffect(Unit) { fetch() } },
        ) {
            when {
                // read the shared state here, not the parameters: the XMB keeps this lambda from the
                // list's first composition, when the fetch had not landed yet
                CustomDriver.remoteLoading || CustomDriver.remote == null -> listOf(com.armsx2.ui.xmb.XmbNode.Action("xmb.driver.fetching", fetching, c.icon) {})
                CustomDriver.remote!!.isEmpty() -> listOf(com.armsx2.ui.xmb.XmbNode.Action("xmb.driver.none", none, c.icon) {})
                else -> CustomDriver.remote!!.groupBy { it.source }.map { (source, drivers) ->
                    com.armsx2.ui.xmb.XmbNode.Folder("xmb.driver.src.$source", source.ifBlank { downloadTitle }, c.icon, "${drivers.size}") {
                        drivers.map { rd ->
                            com.armsx2.ui.xmb.XmbNode.Action(
                                "xmb.driver.remote.${rd.id}",
                                rd.title.ifBlank { rd.assetName },
                                c.icon,
                                listOf(rd.tagName, rd.publishedAt.take(10)).filter(String::isNotBlank).joinToString(" \u00B7 "),
                            ) { download(rd) }
                        }
                    }
                }
            }
        },
    )
    com.armsx2.ui.xmb.XmbCollected(c, com.armsx2.ui.xmb.XmbNode.Action("xmb.driver.import", importTitle, c.icon) { import() })
    if (installed.isNotEmpty()) {
        var ubwcHint by remember { mutableStateOf(CustomDriver.ubwcFlagHint()) }
        var envText by remember { mutableStateOf(CustomDriver.driverEnvText()) }
        val envTitle = str("backend.turnip.env")
        com.armsx2.ui.xmb.XmbCollected(
            c,
            com.armsx2.ui.xmb.XmbNode.Setting(
                "xmb.turnip.ubwc", str("backend.turnip.ubwcHint"), c.icon,
                com.armsx2.ui.xmb.XmbEditor.Toggle({ ubwcHint }) { ubwcHint = it; CustomDriver.setUbwcFlagHint(it) },
                { if (ubwcHint) c.on else c.off },
                str("backend.turnip.ubwcHint.desc"),
            ),
        )
        com.armsx2.ui.xmb.XmbCollected(
            c,
            com.armsx2.ui.xmb.XmbNode.Action("xmb.turnip.env", envTitle, c.icon, envText.ifBlank { "TU_DEBUG=sysmem" } + "   " + str("backend.turnip.env.desc")) {
                com.armsx2.ui.xmb.XmbKeyboard.ask(envTitle, envText) { typed -> envText = typed; CustomDriver.setDriverEnvText(typed) }
            },
        )
    }
}
