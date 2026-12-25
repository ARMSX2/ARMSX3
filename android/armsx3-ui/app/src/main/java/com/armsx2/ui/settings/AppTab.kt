package com.armsx2.ui.settings

import com.armsx2.ui.xmb.XmbOption
import com.armsx2.ui.xmb.XmbController
import com.armsx2.ui.xmb.XmbDialogs
import com.armsx2.ui.xmb.XmbEditor
import com.armsx2.ui.xmb.XmbNode
import com.armsx2.ui.xmb.XmbCollected
import com.armsx2.ui.xmb.LocalXmbCollector
import android.content.Intent
import android.net.Uri
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.foundation.BorderStroke
import android.os.Build
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.graphics.Color
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import android.widget.Toast
import com.armsx2.i18n.I18n
import com.armsx2.i18n.str
import com.armsx2.navigation.AppRoute
import com.armsx2.navigation.UiNavigator
import com.armsx2.packages.FrontendExport
import com.armsx2.runtime.MainActivityRuntime
import com.armsx2.ui.theme.BootLogoPreferences
import com.armsx2.ui.theme.ThemeMode
import com.armsx2.ui.theme.ThemePreferences
import com.armsx2.ui.theme.LauncherOrientationPreferences
import com.armsx2.ui.theme.ToolbarPositionPreferences
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.graphics.Brush
import com.armsx2.ui.theme.LibraryBackgroundColorPreferences
import com.armsx2.ui.theme.LibraryChromePreferences
import java.io.File

/**
 * Fetch RPCS3's per-title recommended settings.
 *
 * Lives here rather than under Performance because it is a one-off maintenance action like
 * the language and theme rows around it, not a tuning knob, and it was unfindable at the
 * bottom of a long tuning list.
 *
 * The core already applies these at boot through get_database_config; this only keeps the
 * on-disk copy current. Manual rather than automatic on launch, since it is a network call
 * to a third party and an emulator should not reach out unasked.
 */
@Composable
private fun ConfigDatabaseRow() {
    val status = remember { mutableStateOf("") }
    val busy = remember { mutableStateOf(false) }
    // Mirrored into state so the toggle and the remove row recompose on change; both read
    // through to SharedPreferences, which Compose cannot observe on its own.
    val stored = remember { mutableStateOf(com.armsx2.config.ConfigDatabase.titleCount()) }
    val applying = remember { mutableStateOf(com.armsx2.config.ConfigDatabase.isEnabled()) }
    val confirmRemove = remember { mutableStateOf(false) }

    val summary = status.value.ifEmpty {
        val count = stored.value
        if (count > 0) I18n.get("perf.configDb.have").format(count)
        else I18n.get("perf.configDb.description")
    }

    // In the XMB: download (or update), apply, and remove, each an item, with the outcome in the
    // XMB's own dialog.
    LocalXmbCollector.current?.let { c ->
        val title = str("perf.configDb.label")
        val applyTitle = str("perf.configDb.apply")
        val applyOn = str("perf.configDb.applyOn")
        val applyOff = str("perf.configDb.applyOff")
        val removeTitle = str("perf.configDb.remove")
        val removeSummary = str("perf.configDb.removeSummary")
        val ok = str("action.ok")
        val cancel = str("action.cancel")
        XmbCollected(
            c,
            XmbNode.Action("xmb.configDb.download", title, c.icon, summary) {
                if (busy.value) return@Action
                busy.value = true
                status.value = I18n.get("perf.configDb.downloading")
                MainActivityRuntime.invoke {
                    val written = withContext(kotlinx.coroutines.Dispatchers.IO) { com.armsx2.config.ConfigDatabase.refresh() }
                    busy.value = false
                    val message = if (written >= 0) {
                        stored.value = written
                        I18n.get("perf.configDb.done").format(written)
                    } else {
                        I18n.get("perf.configDb.failed")
                    }
                    status.value = message
                    withContext(kotlinx.coroutines.Dispatchers.Main) { XmbDialogs.target()?.tell(message, ok) }
                }
            },
        )
        if (stored.value > 0) {
            XmbCollected(
                c,
                XmbNode.Setting(
                    "xmb.configDb.apply", applyTitle, c.icon,
                    XmbEditor.Toggle({ applying.value }) {
                        com.armsx2.config.ConfigDatabase.setEnabled(it)
                        applying.value = it
                        status.value = ""
                    },
                    { if (applying.value) c.on else c.off },
                    if (applying.value) applyOn else applyOff,
                ),
            )
            XmbCollected(
                c,
                XmbNode.Action("xmb.configDb.remove", removeTitle, c.icon, removeSummary) {
                    XmbDialogs.target()?.let { x ->
                        XmbDialogs.ask(x, removeTitle, I18n.get("perf.configDb.removeConfirm").format(stored.value), removeTitle, cancel, {
                            com.armsx2.config.ConfigDatabase.remove()
                            stored.value = 0
                            applying.value = true
                            status.value = I18n.get("perf.configDb.removed")
                        }, {})
                    }
                },
            )
        }
        return
    }

    if (confirmRemove.value) {
        com.armsx2.ui.common.AlertDialog(
            onDismissRequest = { confirmRemove.value = false },
            title = { Text(str("perf.configDb.remove")) },
            text = { Text(I18n.get("perf.configDb.removeConfirm").format(stored.value)) },
            confirmButton = {
                androidx.compose.material3.TextButton(onClick = {
                    confirmRemove.value = false
                    com.armsx2.config.ConfigDatabase.remove()
                    stored.value = 0
                    applying.value = true
                    status.value = I18n.get("perf.configDb.removed")
                }) { Text(str("perf.configDb.remove")) }
            },
            dismissButton = {
                androidx.compose.material3.TextButton(onClick = { confirmRemove.value = false }) {
                    Text(str("action.cancel"))
                }
            },
        )
    }

    Surface(
        onClick = {
            if (busy.value) return@Surface
            busy.value = true
            status.value = I18n.get("perf.configDb.downloading")
            MainActivityRuntime.invoke {
                val written = withContext(kotlinx.coroutines.Dispatchers.IO) {
                    com.armsx2.config.ConfigDatabase.refresh()
                }
                busy.value = false
                // Status text only, no Toast. MainActivityRuntime.invoke resumes on a pool
                // thread, and Toast.makeText there throws "Can't toast on a thread that has
                // not called Looper.prepare()", which crashed the app on every download.
                // Compose state is safe to write from any thread.
                status.value = if (written >= 0) {
                    stored.value = written
                    I18n.get("perf.configDb.done").format(written)
                } else {
                    I18n.get("perf.configDb.failed")
                }
            }
        },
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f),
    ) {
        Column(Modifier.padding(horizontal = 16.dp, vertical = 12.dp)) {
            Text(
                str("perf.configDb.label"),
                color = MaterialTheme.colorScheme.onSurface,
                fontSize = 16.sp,
                fontWeight = FontWeight.SemiBold,
            )
            Spacer(Modifier.height(2.dp))
            Text(
                summary,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                fontSize = 14.sp,
            )
        }
    }

    // Only meaningful once something has been downloaded, so they stay hidden until then
    // rather than offering to toggle and delete nothing.
    if (stored.value > 0) {
        ToggleRow(
            label = str("perf.configDb.apply"),
            value = applying.value,
            description = str(
                if (applying.value) "perf.configDb.applyOn" else "perf.configDb.applyOff",
            ),
            onChange = {
                com.armsx2.config.ConfigDatabase.setEnabled(it)
                applying.value = it
                status.value = ""
            },
        )

        Surface(
            onClick = { confirmRemove.value = true },
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(16.dp),
            color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f),
        ) {
            Column(Modifier.padding(horizontal = 16.dp, vertical = 12.dp)) {
                Text(
                    str("perf.configDb.remove"),
                    color = MaterialTheme.colorScheme.onSurface,
                    fontSize = 16.sp,
                    fontWeight = FontWeight.SemiBold,
                )
                Spacer(Modifier.height(2.dp))
                Text(
                    str("perf.configDb.removeSummary"),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    fontSize = 14.sp,
                )
            }
        }
    }
}

@Composable
fun AppTab() {
    val currentLanguage = I18n.languages.firstOrNull { it.code == I18n.current }
    val appContext = LocalContext.current

    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        // In-app GitHub-release updater, gated on IN_APP_UPDATER. ARMSX3 has no Play build, so
        // unlike ARMSX2 this is not behind a flavor split; see UpdaterEntry's header for what
        // has to change first if that ever stops being true.
        if (com.armsx2.BuildConfig.IN_APP_UPDATER) {
            com.armsx2.update.UpdaterEntry()
        }
        ConfigDatabaseRow()
        GameFoldersRow()
        FrontendExportRow()
        // Issue #188: lets a library manager check what is installed (InstalledTitlesProvider).
        ToggleRow(
            label = str("app.shareInstalled"),
            value = com.armsx2.packages.ShareInstalled.enabled.value,
            description = str("app.shareInstalled.desc"),
            onChange = { com.armsx2.packages.ShareInstalled.set(it) },
        )
        // In the XMB: the languages as a choice, as the console's System Settings lists them.
        LocalXmbCollector.current?.let { c ->
            val languages = I18n.languages
            val labels = languages.map { if (it.code == I18n.SYSTEM_CODE) str("app.language.system") else it.nativeName }
            XmbCollected(
                c,
                XmbNode.Setting(
                    "xmb.language", str("app.language"), c.icon,
                    XmbEditor.Choice(labels, { languages.indexOfFirst { it.code == I18n.selected }.coerceAtLeast(0) }) { i ->
                        languages.getOrNull(i)?.let { I18n.setLanguage(appContext, it.code) }
                    },
                    { labels.getOrNull(languages.indexOfFirst { it.code == I18n.selected }).orEmpty() },
                    str("app.language.desc"),
                ),
            )
        }
        if (LocalXmbCollector.current == null) Surface(
            onClick = { UiNavigator.navigate(AppRoute.Language) },
            modifier = Modifier.fillMaxWidth()
                .controllerFocusable("app.language", RoundedCornerShape(20.dp), onConfirm = { UiNavigator.navigate(AppRoute.Language) }),
            shape = RoundedCornerShape(20.dp),
            color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.72f),
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.46f)),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Surface(
                    modifier = Modifier.size(46.dp),
                    shape = RoundedCornerShape(14.dp),
                    color = MaterialTheme.colorScheme.primaryContainer,
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.Center) {
                        Text("◎", color = MaterialTheme.colorScheme.primary, fontSize = 23.sp, fontWeight = FontWeight.Bold)
                    }
                }
                Spacer(Modifier.width(12.dp))
                Column(Modifier.weight(1f)) {
                    Text(str("app.language"), style = MaterialTheme.typography.titleMedium)
                    Text(
                        if (I18n.selected == I18n.SYSTEM_CODE) str("app.language.system") else currentLanguage?.nativeName ?: "English",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Text("›", color = MaterialTheme.colorScheme.primary, fontSize = 26.sp)
            }
        }

        // The library's look (theme colours, its background and bar) is not the XMB's: XMB mode has
        // Theme Settings for its own, so these stay off its lists.
        if (LocalXmbCollector.current == null) LibraryLookRows()
        AppTabRest()
    }
}

/** The library's own look: the app theme, and the library background's colour, kind and bar. */
@Composable
private fun LibraryLookRows() {
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        // Theme picker. NOT a SegmentedRow: that's a fixed-width Box, so eleven options would
        // squeeze into unreadable slivers — this wraps instead. Driven straight off the enum so
        // adding a colour needs no index bookkeeping; the old version mapped index<->mode by hand
        // in two separate places, which is precisely how such pairs drift out of sync.
        Column(Modifier.fillMaxWidth().padding(vertical = 5.dp)) {
            Text(str("app.theme"), style = MaterialTheme.typography.titleMedium)
            Spacer(Modifier.height(8.dp))
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(7.dp),
                verticalArrangement = Arrangement.spacedBy(7.dp),
            ) {
                // Material You needs Android 12. Hide it below that rather than letting it fall
                // back silently — picking a theme and getting a different one reads as a bug.
                ThemeMode.entries.filter {
                    !it.requiresDynamicColor || Build.VERSION.SDK_INT >= Build.VERSION_CODES.S
                }.forEach { theme ->
                    val apply = { ThemePreferences.set(theme) }
                    FilterChip(
                        selected = ThemePreferences.mode.value == theme,
                        onClick = apply,
                        label = { Text(str("app.theme.${theme.name.lowercase()}")) },
                        shape = RoundedCornerShape(11.dp),
                        modifier = Modifier.controllerFocusable(
                            "app.theme.${theme.name}",
                            RoundedCornerShape(11.dp),
                            onConfirm = apply,
                        ),
                    )
                }
            }

            // OLED black is a MODIFIER on whichever theme is chosen above, not a theme of its own,
            // so "OLED + purple" / "OLED + yellow" are possible (the standalone OLED chip stays as
            // the neutral blue-accent preset). A chip rather than a ToggleRow so it lives with the
            // theme chips and keeps the controllerFocusable registration pad navigation needs.
            Spacer(Modifier.height(10.dp))
            run {
                val toggleOled = { ThemePreferences.setOledBase(!ThemePreferences.oledBase.value) }
                FilterChip(
                    selected = ThemePreferences.oledBase.value,
                    onClick = toggleOled,
                    label = { Text(str("app.theme.oledBase")) },
                    shape = RoundedCornerShape(11.dp),
                    modifier = Modifier.controllerFocusable(
                        "app.theme.oledBase",
                        RoundedCornerShape(11.dp),
                        onConfirm = toggleOled,
                    ),
                )
            }

            // RGB picker, only while Custom is the active theme. The scheme is derived from
            // this colour's hue with saturation/brightness clamped (see customScheme), so the
            // accent stays recognisably what was picked without any channel combination being
            // able to produce unreadable chrome.
            if (ThemePreferences.mode.value == ThemeMode.Custom) {
                val argb = ThemePreferences.customColor.value
                Spacer(Modifier.height(10.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Surface(
                        modifier = Modifier.size(34.dp),
                        shape = RoundedCornerShape(9.dp),
                        color = Color(argb),
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
                    ) {}
                    Spacer(Modifier.width(10.dp))
                    Text(
                        String.format("#%06X", 0xFFFFFF and argb),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                listOf(
                    Triple("app.theme.custom.r", 16, android.graphics.Color.red(argb)),
                    Triple("app.theme.custom.g", 8, android.graphics.Color.green(argb)),
                    Triple("app.theme.custom.b", 0, android.graphics.Color.blue(argb)),
                ).forEach { (labelKey, shift, value) ->
                    IntSliderRow(
                        label = str(labelKey),
                        value = value,
                        min = 0,
                        max = 255,
                        onChange = { channel ->
                            // Replace just this channel, keeping alpha opaque.
                            val cleared = argb and (0xFF shl shift).inv()
                            ThemePreferences.setCustomColor(cleared or (channel shl shift) or (0xFF shl 24))
                        },
                    )
                }
            }
        }

        // Library background (wave) color. Separate from the theme accent above — that only tints
        // the UI chrome; this recolors the animated backdrop itself, with the white waves riding
        // over it. Unset = the built-in blue. Live: XmbGlView's GL thread reads the new color on
        // its next frame (~33ms), so the backdrop updates as the sliders move.
        Column(Modifier.fillMaxWidth().padding(vertical = 5.dp)) {
            Text(str("app.bgColor"), style = MaterialTheme.typography.titleMedium)
            Text(
                str("app.bgColor.desc"),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            // Opt into the lightweight 2D animated backdrop everywhere (the same one older Mali /
            // GL-fail devices already get) instead of the GLES3 XMB wave. The colour options below
            // apply to it too. No effect if a custom background image is set.
            ToggleRow(
                label = str("app.bg.simple"),
                value = com.armsx2.ui.home.LibraryBackground.animated2D.value,
                description = str("app.bg.simple.desc"),
                onChange = { com.armsx2.ui.home.LibraryBackground.setAnimated2D(it) },
            )
            // One plain colour, the one below, with nothing moving (ARMSX2 issue #1094: the sliders
            // only tinted the animated background, and a one-colour PNG was the way to a plain one).
            // Ported from ARMSX2. XMB mode's own list has it too (XmbCollector), and Theme Settings'
            // Background offers it as Solid Color.
            ToggleRow(
                label = str("app.bg.solid"),
                value = com.armsx2.ui.home.LibraryBackground.solid.value,
                description = str("app.bg.solid.desc"),
                onChange = { com.armsx2.ui.home.LibraryBackground.setSolid(it) },
            )
            // Flurry: Calum Robinson's 2002 screensaver, ported and offered as the backdrop.
            // Requested by a tester who has wanted it on a handheld since the Mac original.
            //
            // Off by default and said plainly in the description, because it is a live particle
            // simulation rather than a still: ARMSX2 shipped a looping video behind this same
            // library and removed it in 2.5.9 when the continuous decode turned out to cost real
            // performance. This is opt-in for the same reason.
            ToggleRow(
                label = str("app.bg.flurry"),
                value = com.armsx2.ui.home.LibraryBackground.flurry.value,
                description = str("app.bg.flurry.desc"),
                onChange = { com.armsx2.ui.home.LibraryBackground.setFlurry(it) },
            )
            if (com.armsx2.ui.home.LibraryBackground.flurry.value) {
                val kind = com.armsx2.ui.home.LibraryBackground.saverKind.value
                SegmentedGridRow(
                    label = str("app.bg.saver"),
                    options = listOf("Flurry", "Flux", "Plasma", "SolarWinds", "Hyperspace", "Lattice", "Skyrocket"),
                    selectedIndex = kind,
                    columns = 4,
                    onChange = { com.armsx2.ui.home.LibraryBackground.setSaverKind(it) },
                )
                if (kind == 0) {
                    // Values are Flurry's own preset enum; -1 is "insane" upstream and 99 is this
                    // port's "pick one each time", so the list is not an index range.
                    val presetValues = listOf(99, 0, 1, 2, 3, 4, 5, -1)
                    SegmentedGridRow(
                        label = str("app.bg.flurry.preset"),
                        options = listOf(
                            str("app.bg.flurry.random"), "Water", "Fire", "Psychedelic",
                            "RGB", "Binary", "Classic", "Insane",
                        ),
                        selectedIndex = presetValues
                            .indexOf(com.armsx2.ui.home.LibraryBackground.flurryPreset.value)
                            .coerceAtLeast(0),
                        columns = 4,
                        onChange = {
                            com.armsx2.ui.home.LibraryBackground.setFlurryPreset(presetValues[it])
                        },
                    )
                } else if (kind != 4 && kind != 6) {
                    // Hyperspace and Skyrocket ship no presets upstream, so they show no picker.
                    // Six presets plus this port's 99 for "pick one each time", so not an index
                    // range. Flux and SolarWinds ship their own named defaults; Plasma had none
                    // upstream, so those are built here from the settings its config dialog
                    // exposed.
                    val rssValues = listOf(99, 1, 2, 3, 4, 5, 6)
                    val names = when (kind) {
                        1 -> listOf("Regular", "Hypnotic", "Insane", "Sparklers", "Paradigm", "Galactic")
                        2 -> listOf("Classic", "Tight", "Wide", "Fast", "Slow drift", "Coarse")
                        5 -> listOf("Regular", "Chainmail", "Brass Mesh", "Computer", "Slick", "Tasty")
                        else -> listOf("Regular", "Cosmic Strings", "Cold Pricklies", "Space Fur", "Jiggly", "Undertow")
                    }
                    SegmentedGridRow(
                        label = str("app.bg.flux.preset"),
                        options = listOf(str("app.bg.flurry.random")) + names,
                        selectedIndex = rssValues
                            .indexOf(com.armsx2.ui.home.LibraryBackground.rssPreset.value)
                            .coerceAtLeast(0),
                        columns = 4,
                        onChange = {
                            com.armsx2.ui.home.LibraryBackground.setRssPreset(rssValues[it])
                        },
                    )
                }
            }
            // Colour of the BAR itself (the rounded header pill), as opposed to the animated
            // backdrop the rest of this section controls. Requested because the background picker
            // is labelled "Library Bar Color" but recolours the background — so there was no way to
            // colour the actual bar. "Default" hands it back to the theme.
            run {
                val barArgb = com.armsx2.ui.theme.LibraryChromePreferences.barColor.value
                Spacer(Modifier.height(10.dp))
                Text(str("app.barColor"), style = MaterialTheme.typography.titleMedium)
                Text(
                    str("app.barColor.desc"),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.height(8.dp))
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(7.dp),
                    verticalArrangement = Arrangement.spacedBy(7.dp),
                ) {
                    val clearBar = { com.armsx2.ui.theme.LibraryChromePreferences.setBarColor(0) }
                    FilterChip(
                        selected = barArgb == 0,
                        onClick = clearBar,
                        label = { Text(str("app.barColor.default")) },
                        shape = RoundedCornerShape(11.dp),
                        modifier = Modifier.controllerFocusable(
                            "app.barColor.default", RoundedCornerShape(11.dp), onConfirm = clearBar,
                        ),
                    )
                    com.armsx2.ui.theme.LibraryChromePreferences.BAR_PRESETS.forEach { preset ->
                        val pick = { com.armsx2.ui.theme.LibraryChromePreferences.setBarColor(preset) }
                        val selected = barArgb == preset
                        Surface(
                            onClick = pick,
                            modifier = Modifier.size(34.dp)
                                .controllerFocusable("app.barColor.$preset", RoundedCornerShape(9.dp), onConfirm = pick),
                            shape = RoundedCornerShape(9.dp),
                            color = Color(preset),
                            border = BorderStroke(
                                if (selected) 3.dp else 1.dp,
                                if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outline,
                            ),
                        ) {}
                    }
                }
                // How solid the bar is, for any colour including Default.
                IntSliderRow(
                    label = str("app.barOpacity"),
                    value = com.armsx2.ui.theme.LibraryChromePreferences.barOpacity.value,
                    min = 0,
                    max = 100,
                    description = str("app.barOpacity.desc"),
                    valueFormatter = { "$it%" },
                    onChange = com.armsx2.ui.theme.LibraryChromePreferences::setBarOpacity,
                )
                // How far the library darkens whatever background is behind it.
                IntSliderRow(
                    label = str("app.bgDimming"),
                    value = com.armsx2.ui.theme.LibraryChromePreferences.backgroundDimming.value,
                    min = 0,
                    max = 100,
                    description = str("app.bgDimming.desc"),
                    valueFormatter = { "$it%" },
                    onChange = com.armsx2.ui.theme.LibraryChromePreferences::setBackgroundDimming,
                )
                // The screensaver settings moved to the library's overflow menu, beside the
                // background they show.
            }
            // Continuous RGB hue-cycle — same idea as the theme's RGB mode. While on, the fixed
            // color (presets + sliders) doesn't apply, so it's hidden.
            ToggleRow(
                label = str("app.bgColor.rgb"),
                value = LibraryBackgroundColorPreferences.rgbCycle.value,
                description = str("app.bgColor.rgb.desc"),
                onChange = { LibraryBackgroundColorPreferences.setRgbCycle(it) },
            )
            // The PS3's "Original" colour: one gradient per month, dimming at night. Excludes the
            // RGB cycle; XMB mode uses it whatever this is set to.
            ToggleRow(
                label = str("app.bgColor.monthly"),
                value = LibraryBackgroundColorPreferences.monthly.value,
                description = str("app.bgColor.monthly.desc"),
                onChange = { LibraryBackgroundColorPreferences.setMonthly(it) },
            )
            if (!LibraryBackgroundColorPreferences.rgbCycle.value && !LibraryBackgroundColorPreferences.monthly.value) {
            val customized = LibraryBackgroundColorPreferences.color.value != 0
            val argb = if (customized) LibraryBackgroundColorPreferences.color.value
                       else LibraryBackgroundColorPreferences.DefaultDisplayColor
            val r = android.graphics.Color.red(argb)
            val g = android.graphics.Color.green(argb)
            val b = android.graphics.Color.blue(argb)
            // Custom-slider mode: open when a non-preset colour is active, or the user taps "Custom".
            val customOpen = remember {
                mutableStateOf(customized && LibraryBackgroundColorPreferences.PRESETS.none { it == argb })
            }
            // Quick-pick presets (XMB palette) + a "Custom" chip that reveals the RGB sliders — the
            // same shape as the theme colour picker. The active swatch (or Custom) is ringed.
            Spacer(Modifier.height(9.dp))
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(7.dp),
                verticalArrangement = Arrangement.spacedBy(7.dp),
            ) {
                LibraryBackgroundColorPreferences.PRESETS.forEach { preset ->
                    val selected = !customOpen.value && preset == argb
                    val pick = { customOpen.value = false; LibraryBackgroundColorPreferences.set(preset) }
                    Surface(
                        onClick = pick,
                        modifier = Modifier.size(34.dp)
                            .controllerFocusable("app.bgColor.preset.$preset", RoundedCornerShape(9.dp), onConfirm = pick),
                        shape = RoundedCornerShape(9.dp),
                        color = Color(preset),
                        border = BorderStroke(
                            if (selected) 3.dp else 1.dp,
                            if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outline,
                        ),
                    ) {}
                }
                val pickCustom = {
                    customOpen.value = true
                    if (!customized) LibraryBackgroundColorPreferences.set(LibraryBackgroundColorPreferences.DefaultDisplayColor)
                }
                FilterChip(
                    selected = customOpen.value,
                    onClick = pickCustom,
                    label = { Text(str("app.theme.custom")) },
                    shape = RoundedCornerShape(9.dp),
                    modifier = Modifier.controllerFocusable("app.bgColor.custom", RoundedCornerShape(9.dp), onConfirm = pickCustom),
                )
            }
            // Preview + RGB sliders only in Custom mode (mirrors the theme colour picker).
            if (customOpen.value) {
                Spacer(Modifier.height(8.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Surface(
                        modifier = Modifier.size(width = 66.dp, height = 34.dp),
                        shape = RoundedCornerShape(9.dp),
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
                    ) {
                        Box(
                            Modifier.fillMaxSize().background(
                                Brush.verticalGradient(
                                    listOf(
                                        Color(r * 0.20f / 255f, g * 0.20f / 255f, b * 0.20f / 255f, 1f),
                                        Color(argb),
                                    )
                                )
                            )
                        )
                    }
                    Spacer(Modifier.width(10.dp))
                    Text(
                        String.format("#%06X", 0xFFFFFF and argb),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                listOf(
                    Triple("app.theme.custom.r", 16, r),
                    Triple("app.theme.custom.g", 8, g),
                    Triple("app.theme.custom.b", 0, b),
                ).forEach { (labelKey, shift, value) ->
                    IntSliderRow(
                        label = str(labelKey),
                        value = value,
                        min = 0,
                        max = 255,
                        onChange = { channel ->
                            val cleared = argb and (0xFF shl shift).inv()
                            LibraryBackgroundColorPreferences.set(cleared or (channel shl shift) or (0xFF shl 24))
                        },
                    )
                }
            }
            if (customized) {
                Spacer(Modifier.height(4.dp))
                val reset = {
                    customOpen.value = false
                    LibraryBackgroundColorPreferences.reset()
                }
                OutlinedButton(
                    onClick = reset,
                    modifier = Modifier.controllerFocusable("app.bgColor.reset", onConfirm = reset),
                ) { Text(str("action.reset")) }
            }
            }
        }
    }
}

/** The rest of the App tab, after the library's look. */
@Composable
private fun AppTabRest() {
    val appContext = LocalContext.current
    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        ToggleRow(
            label = str("app.bootLogo"),
            value = BootLogoPreferences.enabled.value,
            description = str("app.bootLogo.desc"),
            onChange = { BootLogoPreferences.set(it) },
        )
        if (BootLogoPreferences.enabled.value) {
            BootIntroRows()
        }

        BackupRestoreRows()

        ToggleRow(
            label = str("app.blockHome"),
            value = com.armsx2.ui.ScreenPinning.enabled.value,
            description = str("app.blockHome.desc"),
            onChange = { com.armsx2.ui.ScreenPinning.set(it) },
        )

        // TV mode (on by default): with it off a TV or monitor just mirrors the handheld, or shows
        // the second-screen panel below. Next to that panel's switch, as both decide what an
        // external display shows; it was on the Underclocking page before.
        ToggleRow(
            label = str("tvmode.label"),
            value = com.armsx2.runtime.TvMode.enabled.value,
            description = str("tvmode.desc"),
            onChange = { com.armsx2.runtime.TvMode.setEnabled(it) },
        )

        ToggleRow(
            label = str("secondScreen.label"),
            value = com.armsx2.SecondScreen.enabled.value,
            description = str("secondScreen.desc"),
            onChange = { com.armsx2.SecondScreen.set(appContext, it) },
        )

        if (com.armsx2.SecondScreen.enabled.value) {
            ToggleRow(
                label = str("secondScreen.moveOsd"),
                value = com.armsx2.SecondScreen.moveOsd.value,
                description = str("secondScreen.moveOsd.desc"),
                onChange = { com.armsx2.SecondScreen.setMoveOsd(it) },
            )
        }

        ToggleRow(
            label = str("app.batteryWarnings"),
            value = com.armsx2.BatteryWatcher.enabled.value,
            description = str("app.batteryWarnings.desc"),
            onChange = { com.armsx2.BatteryWatcher.set(it) },
        )

        ToggleRow(
            label = str("app.libraryMusic"),
            value = com.armsx2.LibraryMusic.enabled.value,
            description = str("app.libraryMusic.desc"),
            onChange = { com.armsx2.LibraryMusic.set(appContext, it) },
        )
        if (com.armsx2.LibraryMusic.enabled.value) {
            IntSliderRow(
                label = str("app.libraryMusic.volume"),
                value = com.armsx2.LibraryMusic.volumePercent.value,
                min = 0,
                max = 100,
                valueFormatter = { "$it%" },
                onChange = { com.armsx2.LibraryMusic.setVolume(it) },
            )
            // Custom track: plays a file the user picked from their own device. The app never
            // ships or redistributes it — same model as importing a texture pack or skin.
            val musicPicker = rememberLauncherForActivityResult(
                ActivityResultContracts.OpenDocument()
            ) { uri ->
                if (uri != null) {
                    val name = androidx.documentfile.provider.DocumentFile
                        .fromSingleUri(appContext, uri)?.name ?: "Custom track"
                    com.armsx2.LibraryMusic.setCustomTrack(appContext, uri, name)
                }
            }
            val custom = com.armsx2.LibraryMusic.customName.value
            Text(
                if (custom != null) str("app.libraryMusic.current").format(custom)
                else str("app.libraryMusic.default"),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(start = 4.dp, top = 2.dp),
            )
            Row(
                Modifier.fillMaxWidth().padding(top = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                val pick = { musicPicker.launch(arrayOf("audio/*")) }
                OutlinedButton(
                    onClick = pick,
                    modifier = Modifier.controllerFocusable("app.libraryMusic.choose", onConfirm = pick),
                ) { Text(str("app.libraryMusic.choose")) }
                if (custom != null) {
                    val reset = { com.armsx2.LibraryMusic.clearCustomTrack(appContext) }
                    OutlinedButton(
                        onClick = reset,
                        modifier = Modifier.controllerFocusable("app.libraryMusic.reset", onConfirm = reset),
                    ) { Text(str("app.libraryMusic.reset")) }
                }
            }
        }

        // In-game pause music. Separate track and separate toggle from the library's: the pause
        // menu was silent, and people sit in it browsing settings mid-game. Off by default —
        // audio starting when you open a menu is startling if you didn't ask for it.
        ToggleRow(
            label = str("app.pauseMusic"),
            value = com.armsx2.PauseMusic.enabled.value,
            description = str("app.pauseMusic.desc"),
            onChange = { com.armsx2.PauseMusic.set(appContext, it) },
        )
        if (com.armsx2.PauseMusic.enabled.value) {
            IntSliderRow(
                label = str("app.pauseMusic.volume"),
                value = com.armsx2.PauseMusic.volumePercent.value,
                min = 0,
                max = 100,
                valueFormatter = { "$it%" },
                onChange = { com.armsx2.PauseMusic.setVolume(it) },
            )
            val pausePicker = rememberLauncherForActivityResult(
                ActivityResultContracts.OpenDocument()
            ) { uri ->
                if (uri != null) {
                    val name = androidx.documentfile.provider.DocumentFile
                        .fromSingleUri(appContext, uri)?.name ?: "Custom track"
                    com.armsx2.PauseMusic.setCustomTrack(appContext, uri, name)
                }
            }
            val pauseCustom = com.armsx2.PauseMusic.customName.value
            Text(
                if (pauseCustom != null) str("app.pauseMusic.current").format(pauseCustom)
                else str("app.pauseMusic.default"),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(start = 4.dp, top = 2.dp),
            )
            Row(
                Modifier.fillMaxWidth().padding(top = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                val pickPause = { pausePicker.launch(arrayOf("audio/*")) }
                OutlinedButton(
                    onClick = pickPause,
                    modifier = Modifier.controllerFocusable("app.pauseMusic.choose", onConfirm = pickPause),
                ) { Text(str("app.pauseMusic.choose")) }
                if (pauseCustom != null) {
                    val resetPause = { com.armsx2.PauseMusic.clearCustomTrack(appContext) }
                    OutlinedButton(
                        onClick = resetPause,
                        modifier = Modifier.controllerFocusable("app.pauseMusic.reset", onConfirm = resetPause),
                    ) { Text(str("app.pauseMusic.reset")) }
                }
            }
        }

        // Menu sound effects. User-provided like the custom track above — the app ships no sounds;
        // the user imports a folder of named clips (select/back/menu/toggle_on/toggle_off/reset/
        // slider). Opt-in (off by default) since there are no bundled defaults to fall back on.
        ToggleRow(
            label = str("app.menuSfx"),
            value = com.armsx2.MenuSfx.enabled.value,
            description = str("app.menuSfx.desc"),
            onChange = { com.armsx2.MenuSfx.set(appContext, it) },
        )
        if (com.armsx2.MenuSfx.enabled.value) {
            IntSliderRow(
                label = str("app.menuSfx.volume"),
                value = com.armsx2.MenuSfx.volumePercent.value,
                min = 0,
                max = 100,
                valueFormatter = { "$it%" },
                onChange = { com.armsx2.MenuSfx.setVolume(it) },
            )
            val sfxPicker = rememberLauncherForActivityResult(
                ActivityResultContracts.OpenDocumentTree()
            ) { uri ->
                if (uri != null) {
                    val n = com.armsx2.MenuSfx.importFromTree(appContext, uri)
                    Toast.makeText(
                        appContext,
                        if (n > 0) I18n.get("app.menuSfx.imported").format(n)
                        else I18n.get("app.menuSfx.importNone"),
                        Toast.LENGTH_LONG,
                    ).show()
                }
            }
            val pack = com.armsx2.MenuSfx.packName.value
            Text(
                if (pack != null) str("app.menuSfx.current").format(pack) else str("app.menuSfx.none"),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(start = 4.dp, top = 2.dp),
            )
            Text(
                str("app.menuSfx.hint"),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(start = 4.dp, top = 2.dp),
            )
            Row(
                Modifier.fillMaxWidth().padding(top = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                val pick = { sfxPicker.launch(null) }
                OutlinedButton(
                    onClick = pick,
                    modifier = Modifier.controllerFocusable("app.menuSfx.choose", onConfirm = pick),
                ) { Text(str("app.menuSfx.choose")) }
                if (pack != null) {
                    val clear = { com.armsx2.MenuSfx.clear(appContext) }
                    OutlinedButton(
                        onClick = clear,
                        modifier = Modifier.controllerFocusable("app.menuSfx.reset", onConfirm = clear),
                    ) { Text(str("app.menuSfx.reset")) }
                }
            }
        }

        // Its own setting rather than part of the pack above. That one is the launcher's menu
        // blips and ships a built-in set; this belongs to the emulator, is a single file, and
        // has no default at all. Folding it in meant "import a folder of clips" silently
        // governed the trophy sound too, which nobody would guess from the control.
        Text(
            str("app.trophySound"),
            style = MaterialTheme.typography.titleMedium,
            modifier = Modifier.padding(top = 10.dp),
        )
        run {
            val trophyPicker = rememberLauncherForActivityResult(
                ActivityResultContracts.OpenDocument()
            ) { uri ->
                if (uri != null) {
                    val ok = com.armsx2.TrophySound.import(appContext, uri)
                    Toast.makeText(
                        appContext,
                        I18n.get(if (ok) "app.trophySound.set" else "app.trophySound.failed"),
                        Toast.LENGTH_LONG,
                    ).show()
                    if (ok) com.armsx2.TrophySound.preview()
                }
            }
            Text(
                str("app.trophySound.desc"),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(start = 4.dp, top = 2.dp),
            )
            val chosen = com.armsx2.TrophySound.fileName.value
            Text(
                if (chosen != null) str("app.trophySound.current").format(chosen)
                else str("app.trophySound.none"),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(start = 4.dp, top = 2.dp),
            )
            // Only once there is a sound to set a level for. Its own slider rather than the menu
            // one above: this plays over a game, those play over a menu, so they do not want the
            // same level.
            if (chosen != null) {
                IntSliderRow(
                    label = str("app.trophySound.volume"),
                    value = com.armsx2.TrophySound.volumePercent.value,
                    min = 0,
                    max = 100,
                    valueFormatter = { "$it%" },
                    onChange = { com.armsx2.TrophySound.setVolume(it) },
                )
            }
            Row(
                Modifier.fillMaxWidth().padding(top = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                val pick = { trophyPicker.launch(arrayOf("audio/*")) }
                OutlinedButton(
                    onClick = pick,
                    modifier = Modifier.controllerFocusable("app.trophySound.choose", onConfirm = pick),
                ) { Text(str("app.trophySound.choose")) }
                if (chosen != null) {
                    val test = { com.armsx2.TrophySound.preview() }
                    OutlinedButton(
                        onClick = test,
                        modifier = Modifier.controllerFocusable("app.trophySound.test", onConfirm = test),
                    ) { Text(str("app.trophySound.test")) }
                    val clear = { com.armsx2.TrophySound.clear() }
                    OutlinedButton(
                        onClick = clear,
                        modifier = Modifier.controllerFocusable("app.trophySound.clear", onConfirm = clear),
                    ) { Text(str("app.trophySound.clear")) }
                }
            }
        }

        // The library's own toolbar, search box, recents shelf and grid: XMB mode has none of them,
        // so their rows are left out of its System Settings rather than offered to do nothing.
        val library = com.armsx2.ui.xmb.LocalXmbCollector.current == null
        if (library) SegmentedRow(
            label = str("app.toolbarPosition"),
            options = listOf(str("app.toolbarPosition.top"), str("app.toolbarPosition.bottom")),
            selectedIndex = if (ToolbarPositionPreferences.atBottom.value) 1 else 0,
            onChange = { ToolbarPositionPreferences.set(it == 1) },
        )

        // Launcher/library rotation — independent of the per-game renderer rotation (Renderer tab).
        SegmentedRow(
            label = str("app.launcherRotation"),
            options = listOf(
                str("app.launcherRotation.device"),
                str("app.launcherRotation.landscape"),
                str("app.launcherRotation.portrait"),
                str("app.launcherRotation.auto"),
            ),
            selectedIndex = LauncherOrientationPreferences.mode.value.coerceIn(0, 3),
            description = str("app.launcherRotation.desc"),
            onChange = {
                LauncherOrientationPreferences.set(it)
                MainActivityRuntime.instance?.applyEmulationOrientation()  // live-apply (no game running)
            },
        )

        if (library) ToggleRow(
            label = str("app.library.search"),
            value = LibraryChromePreferences.showSearch.value,
            description = str("app.library.search.desc"),
            onChange = LibraryChromePreferences::setShowSearch,
        )

        // Text entry: our own on-screen keyboard (default, gamepad-navigable) vs the Android IME.
        // Seeded via refreshUseSystemIme() because this row can compose before the keyboard has
        // ever been opened, which is the only other place the preference gets read.
        run {
            remember { com.armsx2.ui.home.LibraryKeyboard.refreshUseSystemIme() }
            ToggleRow(
                label = str("app.keyboard.systemIme"),
                value = com.armsx2.ui.home.LibraryKeyboard.useSystemIme.value,
                description = str("app.keyboard.systemIme.desc"),
                onChange = com.armsx2.ui.home.LibraryKeyboard::setUseSystemIme,
            )
        }

        if (library) ToggleRow(
            label = str("app.library.recents"),
            value = LibraryChromePreferences.showRecents.value,
            description = str("app.library.recents.desc"),
            onChange = LibraryChromePreferences::setShowRecents,
        )

        ToggleRow(
            label = str("app.library.autoPlaylists"),
            value = com.armsx2.AutoPlaylists.enabled.value,
            description = str("app.library.autoPlaylists.desc"),
            onChange = com.armsx2.AutoPlaylists::set,
        )

        // Moved off the library overflow menu, where it was the odd one out: every other
        // library-appearance preference already lives here beside cover size and opacity.
        if (library) ToggleRow(
            label = str("games.overflow.gridNames"),
            value = com.armsx2.GridLabels.show.value,
            description = str("app.library.gridNames.desc"),
            onChange = { com.armsx2.GridLabels.set(it) },
        )

        if (library) IntSliderRow(
            label = str("app.library.coverSize"),
            value = (com.armsx2.ui.UiScale.coverScale.value * 100f).toInt().coerceIn(75, 250),
            min = 75,
            max = 250,
            valueFormatter = { "$it%" },
            onChange = { com.armsx2.ui.UiScale.setCoverScale(it / 100f) },
        )

        if (library) IntSliderRow(
            label = str("app.library.opacity"),
            value = LibraryChromePreferences.libraryOpacity.value,
            min = 20,
            max = 100,
            valueFormatter = { "$it%" },
            onChange = LibraryChromePreferences::setLibraryOpacity,
        )

        ClearCacheRow()
        ResetAllSettingsRow()
    }
}

/** Clear cached, regenerable data: compiled shader/pipeline caches (Vulkan + GL) and
 *  the cover-art image cache. All of it rebuilds automatically, so this only frees space
 *  and forces a clean rebuild — handy after a driver change or if a cache looks corrupt. */
@Composable
private fun ClearCacheRow() {
    val context = LocalContext.current
    var status by remember { mutableStateOf("") }
    Surface(
        onClick = { status = clearAppCaches(context) },
        modifier = Modifier.fillMaxWidth()
            .controllerFocusable("app.clearCache", RoundedCornerShape(20.dp), onConfirm = { status = clearAppCaches(context) }),
        shape = RoundedCornerShape(20.dp),
        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.72f),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.46f)),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Surface(
                modifier = Modifier.size(46.dp),
                shape = RoundedCornerShape(14.dp),
                color = MaterialTheme.colorScheme.primaryContainer,
            ) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.Center) {
                    Text("🧹", fontSize = 21.sp)
                }
            }
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(str("app.clearCache"), style = MaterialTheme.typography.titleMedium)
                Text(
                    status.ifEmpty { str("app.clearCache.desc") },
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

/** Put every global setting back to its default in one go.
 *
 *  The per-tab Reset in the top bar only covers the page you are looking at, which is right for
 *  undoing one experiment but tedious when a config has drifted across half a dozen tabs. This is
 *  the "start clean" button. Per-game overrides are deliberately left alone: they belong to
 *  individual games, are invisible from here, and wiping them from a global page would be a
 *  surprise. Controller binds live in ControllerMappings and keep their own reset. */
@Composable
private fun GameFoldersRow() {
    val context = LocalContext.current
    val dirs = MainActivityRuntime.romsDirs.value

    // The picker, the list and the remove action all go through setRomsDirs, which is the
    // same entry point first-run setup uses. Nothing here is new plumbing: romsDirs has
    // always been a List<String> persisted as a JSON array, and HomeScreen re-scans on
    // LaunchedEffect(directories, ...), so adding a folder refreshes the library by itself.
    // The only thing that was missing was a way to reach it once setup had completed.
    // Falls back to our own browser where the device has no system folder picker (issue #186);
    // a folder chosen there is stored as a plain path.
    val picker = com.armsx2.ui.common.rememberFolderPicker(
        title = str("app.gameFolders.add"),
        onTree = { uri ->
            // Persist the grant before storing the path. A SAF uri that outlives its permission
            // reads as an empty folder rather than an error, which looks like the folder was
            // added and silently contains nothing.
            runCatching {
                context.contentResolver.takePersistableUriPermission(
                    uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION,
                )
            }
            MainActivityRuntime.setRomsDirs((dirs + uri.toString()).distinct())
        },
        onPath = { MainActivityRuntime.setRomsDirs((dirs + it.absolutePath).distinct()) },
    )

    // In the XMB: a list of its own, each folder (Triangle removes it) and Add Folder.
    LocalXmbCollector.current?.let { c ->
        val title = str("app.gameFolders")
        val hint = str("app.gameFolders.hint")
        val addTitle = str("app.gameFolders.add")
        val removeTitle = str("app.gameFolders.remove")
        val count = if (dirs.isEmpty()) str("app.gameFolders.none") else I18n.get("app.gameFolders.count").format(dirs.size)
        XmbCollected(
            c,
            XmbNode.Folder("xmb.gameFolders", title, c.icon, "$count   $hint", live = true) {
                val now = MainActivityRuntime.romsDirs.value
                now.map { raw ->
                    val remove = XmbOption(removeTitle) { MainActivityRuntime.setRomsDirs(MainActivityRuntime.romsDirs.value - raw) }
                    XmbNode.Action("xmb.gameFolders.$raw", com.armsx2.storage.StorageLabel.forFolder(context, raw), c.icon, raw, listOf(remove)) {
                        XmbDialogs.target()?.let { x -> x.options = XmbController.Options(com.armsx2.storage.StorageLabel.forFolder(context, raw), listOf(remove)) }
                    }
                } + XmbNode.Action("xmb.gameFolders.add", addTitle, c.icon, hint) { picker() }
            },
        )
        return
    }

    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(20.dp),
        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.72f),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.46f)),
    ) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 12.dp)) {
            Text(str("app.gameFolders"), style = MaterialTheme.typography.titleMedium)
            Text(
                if (dirs.isEmpty()) str("app.gameFolders.none")
                else I18n.get("app.gameFolders.count").format(dirs.size),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.height(8.dp))

            dirs.forEach { raw ->
                // Reachability is per folder, not global. romsAccessible() answers "can we
                // start at all" with .any{}, which is the wrong question here: with two
                // locations a revoked grant (an unmounted card, typically) would otherwise
                // just show half a library with no explanation.
                val ok = remember(raw) {
                    if (raw.startsWith("/")) {
                        // A folder from our own browser: a path, read through All files access.
                        com.armsx2.ui.common.canBrowse() && java.io.File(raw).isDirectory
                    } else {
                        runCatching {
                            context.contentResolver.persistedUriPermissions.any {
                                it.uri.toString() == raw && it.isReadPermission
                            }
                        }.getOrDefault(false)
                    }
                }
                Row(
                    modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f)) {
                        Text(
                            com.armsx2.storage.StorageLabel.forFolder(context, raw),
                            style = MaterialTheme.typography.bodyMedium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        if (!ok) {
                            Text(
                                str("app.gameFolders.unavailable"),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.error,
                            )
                        }
                    }
                    TextButton(onClick = { MainActivityRuntime.setRomsDirs(dirs - raw) }) {
                        Text(str("app.gameFolders.remove"))
                    }
                }
            }

            Spacer(Modifier.height(4.dp))
            OutlinedButton(onClick = picker, modifier = Modifier.fillMaxWidth()) {
                Text(str("app.gameFolders.add"))
            }
            Spacer(Modifier.height(6.dp))
            Text(
                str("app.gameFolders.hint"),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

/**
 * Issue #157: folders that get a .ps3 file for each installed game, for launcher frontends.
 *
 * Laid out like Game Folders above it, because it is the same kind of list: people keep more than
 * one ROM folder. Each folder says how many games it holds or why its last sync failed, and has
 * its own file format, since two folders can be read by two different frontends.
 */
@Composable
private fun FrontendExportRow() {
    val context = LocalContext.current
    remember { runCatching { FrontendExport.load() } }
    val targets = FrontendExport.targets.value

    val picker = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocumentTree()
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        // Write as well as read: the export creates and deletes files in there.
        runCatching {
            context.contentResolver.takePersistableUriPermission(
                uri,
                Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION,
            )
        }
        FrontendExport.addFolder(context, uri)
    }

    // In the XMB: a list of its own, with what it is for under it: the folders (each with its
    // file format, Triangle removes it), Add Folder and Export Now.
    LocalXmbCollector.current?.let { c ->
        val title = str("app.frontendExport")
        val hint = str("app.frontendExport.hint")
        val addTitle = str("app.frontendExport.add")
        val nowTitle = str("app.frontendExport.now")
        val removeTitle = str("app.frontendExport.remove")
        val formatTitle = str("app.frontendExport.format")
        val off = str("common.off")
        XmbCollected(
            c,
            XmbNode.Folder(
                "xmb.frontendExport", title, c.icon,
                if (targets.isEmpty()) "$off   $hint" else I18n.get("app.frontendExport.folders").format(targets.size),
                live = true,
            ) {
                buildList {
                    FrontendExport.targets.value.forEach { target ->
                        val label = com.armsx2.storage.StorageLabel.forFolder(context, target.uri)
                        val formats = FrontendExport.Format.entries
                        add(
                            XmbNode.Setting(
                                "xmb.frontendExport.${target.uri}", label, c.icon,
                                XmbEditor.Choice(formats.map { it.sample }, { formats.indexOf(target.format).coerceAtLeast(0) }) { i ->
                                    FrontendExport.setFormat(context, target.uri, formats[i])
                                },
                                { "$formatTitle: ${target.format.sample}   " + I18n.get("app.frontendExport.count").format(FrontendExport.exported[target.uri] ?: 0) },
                            ),
                        )
                        add(XmbNode.Action("xmb.frontendExport.${target.uri}.remove", "$removeTitle: $label", c.icon) { FrontendExport.removeFolder(target.uri) })
                    }
                    add(XmbNode.Action("xmb.frontendExport.add", addTitle, c.icon, hint) { runCatching { picker.launch(null) } })
                    if (FrontendExport.targets.value.isNotEmpty()) {
                        add(XmbNode.Action("xmb.frontendExport.now", nowTitle, c.icon) { FrontendExport.requestSync(context, force = true) })
                    }
                }
            },
        )
        return
    }

    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(20.dp),
        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.72f),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.46f)),
    ) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 12.dp)) {
            Text(str("app.frontendExport"), style = MaterialTheme.typography.titleMedium)
            Text(
                if (targets.isEmpty()) str("common.off")
                else I18n.get("app.frontendExport.folders").format(targets.size),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (targets.isNotEmpty() && FrontendExport.storageProblem.value) {
                Text(
                    str("app.frontendExport.storageProblem"),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }
            Spacer(Modifier.height(8.dp))

            targets.forEachIndexed { index, target ->
                val problem = FrontendExport.folderProblem[target.uri] == true
                Row(
                    modifier = Modifier.fillMaxWidth().padding(top = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f)) {
                        Text(
                            com.armsx2.storage.StorageLabel.forFolder(context, target.uri),
                            style = MaterialTheme.typography.bodyMedium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            if (problem) str("app.frontendExport.folderProblem")
                            else I18n.get("app.frontendExport.count").format(FrontendExport.exported[target.uri] ?: 0),
                            style = MaterialTheme.typography.bodySmall,
                            color = if (problem) MaterialTheme.colorScheme.error
                            else MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    val remove = { FrontendExport.removeFolder(target.uri) }
                    TextButton(
                        onClick = remove,
                        modifier = Modifier.controllerFocusable("app.frontendExport.$index.remove", onConfirm = remove),
                    ) {
                        Text(str("app.frontendExport.remove"))
                    }
                }
                Text(
                    str("app.frontendExport.format"),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                FlowRow(
                    modifier = Modifier.padding(top = 4.dp, bottom = 8.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    FrontendExport.Format.entries.forEach { format ->
                        val apply = { FrontendExport.setFormat(context, target.uri, format) }
                        FilterChip(
                            selected = target.format == format,
                            onClick = apply,
                            // A sample of the file itself, which reads the same in every language.
                            label = { Text(format.sample) },
                            shape = RoundedCornerShape(11.dp),
                            modifier = Modifier.controllerFocusable(
                                "app.frontendExport.$index.format.${format.key}",
                                RoundedCornerShape(11.dp),
                                onConfirm = apply,
                            ),
                        )
                    }
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                val add = { runCatching { picker.launch(null) }; Unit }
                OutlinedButton(
                    onClick = add,
                    modifier = Modifier.weight(1f)
                        .controllerFocusable("app.frontendExport.add", onConfirm = add),
                ) {
                    Text(str("app.frontendExport.add"))
                }
                if (targets.isNotEmpty()) {
                    val now = { FrontendExport.requestSync(context, force = true) }
                    OutlinedButton(
                        onClick = now,
                        modifier = Modifier.weight(1f)
                            .controllerFocusable("app.frontendExport.now", onConfirm = now),
                    ) {
                        Text(str("app.frontendExport.now"))
                    }
                }
            }
            Spacer(Modifier.height(6.dp))
            Text(
                str("app.frontendExport.hint"),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun ResetAllSettingsRow() {
    var confirming by remember { mutableStateOf(false) }

    Surface(
        onClick = { confirming = true },
        modifier = Modifier.fillMaxWidth()
            .controllerFocusable("app.resetAll", RoundedCornerShape(20.dp), onConfirm = { confirming = true }),
        shape = RoundedCornerShape(20.dp),
        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.72f),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.error.copy(alpha = 0.46f)),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Surface(
                modifier = Modifier.size(46.dp),
                shape = RoundedCornerShape(14.dp),
                color = MaterialTheme.colorScheme.errorContainer,
            ) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.Center) {
                    Text("↺", fontSize = 21.sp)
                }
            }
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(str("app.resetAll"), style = MaterialTheme.typography.titleMedium)
                Text(
                    str("app.resetAll.desc"),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }

    if (confirming) {
        com.armsx2.ui.common.ConfirmOverlay(
            title = str("app.resetAll"),
            message = str("app.resetAll.confirm"),
            confirmLabel = str("action.reset"),
            destructive = true,
            idPrefix = "settings-reset-all",
            onConfirm = {
                val defaults = com.armsx2.config.Settings()
                com.armsx2.ui.InGameOverlay.settingsState.value = defaults
                com.armsx2.config.ConfigStore.saveGlobal(defaults)
                // Two stores this reset used to miss, and either can decide how a game runs. A
                // tester pressed it for stock settings and still booted Killzone 3 on the PPU
                // interpreter with Vblank Rate 1. A decoder can sit in a game's own settings, and
                // a vblank rate only in All Core Settings.
                com.armsx2.config.ConfigStore.forgetPerGameDecoders()
                runCatching { com.armsx2.config.CoreSettingOverrides.forgetAll() }

                // Push straight to the core when a game is live, the same way the per-tab reset
                // does. Without this the UI shows defaults while the running VM keeps the old
                // values until the next boot.
                if (MainActivityRuntime.nativeReady.value &&
                    MainActivityRuntime.eState.value != com.armsx2.EmuState.STOPPED) {
                    runCatching { defaults.applyTo() }
                }

                confirming = false
            },
            onDismiss = { confirming = false },
        )
    }
}

/** Custom boot intro: a video the user picked plays at launch in place of the bundled one. See
 *  [com.armsx2.BootIntro]. The copy runs on IO, since a video can be hundreds of MB. */
@Composable
private fun BootIntroRows() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf(false) }
    // Shown inline rather than as a Toast: Android 12+ cuts a toast at two lines, which ate
    // the half of the message that says what to pick instead. Held as a key so it follows a
    // language change.
    var problem by remember { mutableStateOf<String?>(null) }

    val picker = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        busy = true
        problem = null
        scope.launch {
            val result = withContext(Dispatchers.IO) { com.armsx2.BootIntro.importVideo(context, uri) }
            busy = false
            problem = when (result) {
                com.armsx2.BootIntro.ImportResult.Ok -> null
                com.armsx2.BootIntro.ImportResult.TooLarge -> "app.bootLogo.tooLarge"
                com.armsx2.BootIntro.ImportResult.NotVideo -> "app.bootLogo.notVideo"
                com.armsx2.BootIntro.ImportResult.Unreadable -> "app.bootLogo.unreadable"
            }
        }
    }

    val custom = com.armsx2.BootIntro.customName.value
    Text(
        when {
            busy -> str("app.bootLogo.importing")
            custom != null -> str("app.bootLogo.current").format(custom)
            else -> str("app.bootLogo.default")
        },
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(start = 4.dp, top = 2.dp),
    )
    problem?.let { key ->
        Text(
            str(key),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.error,
            modifier = Modifier.padding(start = 4.dp),
        )
    }
    FlowRow(
        Modifier.fillMaxWidth().padding(top = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        val pick = { if (!busy) picker.launch(arrayOf("video/*")) }
        OutlinedButton(
            onClick = pick,
            enabled = !busy,
            modifier = Modifier.controllerFocusable("app.bootLogo.choose", onConfirm = pick),
        ) { Text(str("app.bootLogo.choose")) }
        val preview = { if (!busy) com.armsx2.BootIntro.preview(context) }
        OutlinedButton(
            onClick = preview,
            enabled = !busy,
            modifier = Modifier.controllerFocusable("app.bootLogo.preview", onConfirm = preview),
        ) { Text(str("app.bootLogo.preview")) }
        if (custom != null) {
            val reset = {
                if (!busy) {
                    problem = null
                    com.armsx2.BootIntro.clear(context)
                }
            }
            OutlinedButton(
                onClick = reset,
                enabled = !busy,
                modifier = Modifier.controllerFocusable("app.bootLogo.reset", onConfirm = reset),
            ) { Text(str("app.bootLogo.reset")) }
        }
    }
}

/** Export / import everything a reinstall would destroy: save states, memory cards, artwork,
 *  per-game settings, controller profiles, patches and every preference. ROMs and BIOS are left
 *  out — those live outside the app and survive on their own. See [com.armsx2.BackupManager]. */
@Composable
private fun BackupRestoreRows() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf(false) }
    var status by remember { mutableStateOf("") }

    // Both directions run on IO: a full data root is tens to hundreds of MB and would jank (or ANR)
    // on the main thread. `busy` blocks a second tap while one is in flight.
    val exporter = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/zip")
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        busy = true
        status = I18n.get("app.backup.working")
        scope.launch(Dispatchers.IO) {
            val r = runCatching {
                context.contentResolver.openOutputStream(uri)?.use {
                    com.armsx2.BackupManager.export(context, it)
                } ?: com.armsx2.BackupManager.BackupResult(false, "could not open destination")
            }.getOrElse { com.armsx2.BackupManager.BackupResult(false, it.message ?: "failed") }
            withContext(Dispatchers.Main) {
                busy = false
                status = if (r.ok) I18n.get("app.backup.exported").replace("%s", r.detail)
                         else I18n.get("app.backup.failed").replace("%s", r.detail)
                Toast.makeText(context, status, Toast.LENGTH_LONG).show()
            }
        }
    }
    val importer = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        busy = true
        status = I18n.get("app.backup.working")
        scope.launch(Dispatchers.IO) {
            val r = runCatching {
                context.contentResolver.openInputStream(uri)?.use {
                    com.armsx2.BackupManager.restore(context, it)
                } ?: com.armsx2.BackupManager.BackupResult(false, "could not open file")
            }.getOrElse { com.armsx2.BackupManager.BackupResult(false, it.message ?: "failed") }
            withContext(Dispatchers.Main) {
                busy = false
                status = if (r.ok) I18n.get("app.backup.imported").replace("%s", r.detail)
                         else I18n.get("app.backup.failed").replace("%s", r.detail)
                Toast.makeText(context, status, Toast.LENGTH_LONG).show()
                // Preferences are read once at startup, so this process would keep serving the old
                // values and then overwrite the restored XML on its next write. Restart to adopt.
                if (r.ok) MainActivityRuntime.restartApp(context)
            }
        }
    }

    val doExport = { if (!busy) exporter.launch(com.armsx2.BackupManager.suggestedName(context)) }
    val doImport = {
        if (!busy) importer.launch(arrayOf("application/zip", "application/octet-stream"))
    }

    BackupActionRow("💾", "app.backup.export", "app.backup.export.desc", status, busy, doExport)
    BackupActionRow("📥", "app.backup.import", "app.backup.import.desc", "", busy, doImport)
    GameSettingsTransferRows(busy)

    // Save-data import. Sits here rather than in a library screen because it is the same act as
    // Restore -- bringing files the app cannot otherwise receive into its own data folder.
    //
    // It exists because of a platform rule: Android 11 stopped third-party file managers from
    // writing into Android/data, so dropping a downloaded roster into savedata/ now fails with
    // EACCES no matter which file manager is used. We are the only process that can still write
    // there. Reported against All Pro Football 2K8.
    //
    // Two rows because the two pickers are different intents and a user has whichever they have:
    // an archive straight from a download, or an already-unzipped folder.
    val onImported = { r: com.armsx2.SaveDataImporter.Outcome ->
        busy = false
        val names = r.saves.joinToString(", ") { s -> s.title?.takeIf { it.isNotBlank() } ?: s.dirName }
        status = when {
            // Copy-protected saves import perfectly and then crash the game, because we hand
            // it ciphertext where its save structure should be. Say so at import, since after
            // this point the only symptom is a segfault in recompiled code.
            r.ok && r.merged.isNotEmpty() -> {
                val m = r.merged.first()
                I18n.get("app.savedata.merged")
                    .replace("%1", m.second.joinToString(", "))
                    .replace("%2", m.first)
            }
            r.ok && r.encrypted.isNotEmpty() ->
                I18n.get("app.savedata.encrypted").replace("%s", r.encrypted.joinToString(", "))
            r.ok && r.saves.any { it.replaced } -> I18n.get("app.savedata.replaced").replace("%s", names)
            r.ok -> I18n.get("app.savedata.done").replace("%s", names)
            // A cancelled picker reports no error; saying "failed" at someone who backed out
            // themselves is noise.
            r.error == null -> ""
            else -> I18n.get("app.savedata.failed").replace("%s", r.error)
        }
        if (status.isNotEmpty()) Toast.makeText(context, status, Toast.LENGTH_LONG).show()
    }
    val saveArchivePicker = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        busy = true
        status = I18n.get("app.savedata.working")
        scope.launch(Dispatchers.IO) {
            val r = com.armsx2.SaveDataImporter.importArchive(context, uri)
            withContext(Dispatchers.Main) { onImported(r) }
        }
    }
    val saveFolderPicker = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocumentTree()
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        busy = true
        status = I18n.get("app.savedata.working")
        scope.launch(Dispatchers.IO) {
            val r = com.armsx2.SaveDataImporter.importFolder(context, uri)
            withContext(Dispatchers.Main) { onImported(r) }
        }
    }
    val doSaveImport = {
        if (!busy) saveArchivePicker.launch(arrayOf("application/zip", "application/octet-stream"))
    }
    val doSaveFolderImport = { if (!busy) saveFolderPicker.launch(null) }

    BackupActionRow("🎮", "app.savedata.import", "app.savedata.import.desc", "", busy, doSaveImport)
    BackupActionRow(
        "📂", "app.savedata.importFolder", "app.savedata.importFolder.desc", "", busy,
        doSaveFolderImport,
    )
    // Under both imports because it is the usual reason one fails: a save copied off a console is
    // still encrypted with that console's keys, and a game handed one can crash rather than refuse.
    Text(
        str("app.savedata.apolloNote"),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(horizontal = 14.dp),
    )

    // Deleting saves. The app is the ONLY thing that can: Android 11 blocks file managers from
    // Android/data, and adb can remove the files but not the directory (rmdir returns EPERM, and
    // run-as is refused for a release build). A save folder left without a PARAM.SFO hung Sonic
    // '06 in cellSaveDataFixedLoad with no error on screen, and there was no way to clear it from
    // inside the app -- short of a reinstall, which takes everything else with it.
    //
    // Damaged saves are listed rather than hidden. They are the ones worth removing.
    // Null until it has been read
    var saveList by remember { mutableStateOf<List<com.armsx2.SaveDataManager.Entry>?>(null) }
    var savesShown by remember { mutableStateOf(false) }

    val refreshSaves = {
        scope.launch(Dispatchers.IO) {
            val items = com.armsx2.SaveDataManager.list()
            withContext(Dispatchers.Main) { saveList = items }
        }
        Unit
    }

    // Asked first; both lists are read again once the save is gone.
    val removeSave = { entry: com.armsx2.SaveDataManager.Entry ->
        com.armsx2.ui.common.GlobalConfirm.ask(
            title = I18n.get("app.savedata.manage.remove.title"),
            message = I18n.get("app.savedata.manage.remove.body").replace("%s", entry.label),
            confirmLabel = I18n.get("packages.licence.remove"),
            destructive = true,
        ) {
            scope.launch(Dispatchers.IO) {
                val ok = com.armsx2.SaveDataManager.delete(entry)
                val items = com.armsx2.SaveDataManager.list()
                withContext(Dispatchers.Main) {
                    saveList = items
                    val said = I18n.get(if (ok) "app.savedata.manage.removed" else "app.savedata.manage.remove.failed")
                    val xmb = XmbDialogs.target()
                    if (xmb != null) xmb.tell(said, I18n.get("action.ok"), error = !ok)
                    else Toast.makeText(context, said, Toast.LENGTH_SHORT).show()
                }
            }
        }
    }
    val saveDetail = { entry: com.armsx2.SaveDataManager.Entry ->
        if (entry.malformed) I18n.get("app.savedata.manage.malformed")
        else "${entry.dirName} · ${com.armsx2.SaveDataManager.formatSize(entry.bytes)}"
    }

    val collector = LocalXmbCollector.current
    if (collector != null) {
        // In the XMB: a list of the saves, each under its own picture, as the console's Saved Data
        // Utility has them. The rows below are plain text, which the XMB would not see.
        val title = str("app.savedata.manage")
        val none = str("app.savedata.manage.empty")
        val remove = str("packages.licence.remove")
        XmbCollected(
            collector,
            XmbNode.Folder(
                "xmb.savedata", title, collector.icon, str("app.savedata.manage.desc"), live = true,
                host = { androidx.compose.runtime.LaunchedEffect(Unit) { refreshSaves() } },
            ) {
                val now = saveList
                when {
                    now == null -> listOf(XmbNode.Action("xmb.savedata.loading", "…", collector.icon) {})
                    now.isEmpty() -> listOf(XmbNode.Action("xmb.savedata.none", none, collector.icon) {})
                    else -> now.map { entry ->
                        XmbNode.Action(
                            "xmb.savedata.${entry.dirName}",
                            entry.label,
                            entry.icon?.let { com.armsx2.ui.xmb.XmbIcon(model = it, glyph = "💾") } ?: collector.icon,
                            saveDetail(entry),
                            options = listOf(XmbOption(remove) { removeSave(entry) }),
                        ) { removeSave(entry) }
                    }
                }
            },
        )
    } else {
        BackupActionRow("💾", "app.savedata.manage", "app.savedata.manage.desc", "", busy) {
            savesShown = !savesShown
            if (savesShown) refreshSaves()
        }
    }

    if (savesShown) {
        val shown = saveList.orEmpty()
        if (shown.isEmpty()) {
            Text(
                if (saveList == null) "…" else str("app.savedata.manage.empty"),
                style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.padding(start = 48.dp, top = 4.dp, bottom = 8.dp),
            )
        } else {
            shown.forEach { entry ->
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(start = 48.dp, end = 12.dp, top = 4.dp, bottom = 4.dp),
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(entry.label, style = MaterialTheme.typography.bodyMedium)
                        Text(saveDetail(entry), style = MaterialTheme.typography.bodySmall)
                    }
                    TextButton(
                        onClick = { removeSave(entry) },
                        modifier = Modifier.controllerFocusable(
                            "savedata.remove.${entry.dirName}", RoundedCornerShape(20.dp),
                            onConfirm = { removeSave(entry) },
                        ),
                    ) { Text(str("packages.licence.remove")) }
                }
            }
        }
    }

    // Factory reset. Sits with Backup/Restore because Export is the thing to do first — the
    // prompt says so. Routed through GlobalConfirm rather than a local overlay: this row is
    // inside a scrolling tab, so a scrim drawn here would clip to the row's bounds.
    val doReset = {
        if (!busy) {
            com.armsx2.ui.common.GlobalConfirm.ask(
                title = I18n.get("app.reset.title"),
                message = I18n.get("app.reset.message"),
                confirmLabel = I18n.get("app.reset.confirm"),
                destructive = true,
            ) { MainActivityRuntime.resetAppToDefaults(context) }
        }
    }
    BackupActionRow("♻️", "app.reset", "app.reset.desc", "", busy, doReset)
}

@Composable
internal fun BackupActionRow(
    emoji: String,
    labelKey: String,
    descKey: String,
    status: String,
    busy: Boolean,
    onClick: () -> Unit,
) {
    Surface(
        onClick = onClick,
        enabled = !busy,
        modifier = Modifier.fillMaxWidth()
            .controllerFocusable(labelKey, RoundedCornerShape(20.dp), onConfirm = onClick),
        shape = RoundedCornerShape(20.dp),
        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.72f),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.46f)),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Surface(
                modifier = Modifier.size(46.dp),
                shape = RoundedCornerShape(14.dp),
                color = MaterialTheme.colorScheme.primaryContainer,
            ) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.Center) {
                    Text(emoji, fontSize = 21.sp)
                }
            }
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(str(labelKey), style = MaterialTheme.typography.titleMedium)
                Text(
                    status.ifEmpty { str(descKey) },
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

/** Delete shader/pipeline caches (assetCopyRoot/cache) + the OS cache dir (Coil image
 *  cache, temp files). Returns a human-readable summary for the row + a toast. */
private fun clearAppCaches(context: android.content.Context): String {
    var removed = 0
    var bytes = 0L
    fun wipe(dir: File?) {
        val entries = dir?.listFiles() ?: return
        for (f in entries) {
            val size = if (f.isFile) f.length() else 0L
            val ok = if (f.isDirectory) f.deleteRecursively() else runCatching { f.delete() }.getOrDefault(false)
            if (ok) { removed++; bytes += size }
        }
    }
    // Compiled shader / pipeline caches live under the app-private asset-copy root.
    wipe(File(MainActivityRuntime.assetCopyRoot(context), "cache"))
    // Coil cover-art cache + any transient files in the OS-managed cache dir.
    wipe(context.cacheDir)
    val summary = if (removed > 0) {
        val mb = bytes / (1024.0 * 1024.0)
        if (mb >= 0.1) I18n.get("app.clearCache.done").replace("%s", String.format("%.1f MB", mb))
        else I18n.get("app.clearCache.doneSmall")
    } else {
        I18n.get("app.clearCache.empty")
    }
    Toast.makeText(context, summary, Toast.LENGTH_SHORT).show()
    return summary
}
