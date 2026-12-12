package com.armsx2.remoteplay

import android.content.Context
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.armsx2.i18n.str
import com.armsx2.ui.common.ArmsBackdrop
import com.armsx2.ui.common.ArmsTopBar
import com.armsx2.ui.common.GlassPanel
import com.armsx2.ui.settings.controllerFocusable
import com.armsx3.Rpcs3Bridge

/**
 * Remote play only, for a phone whose CPU cannot run the emulator core (ARMv8.0: no LSE atomics
 * or RDMA, see Rpcs3Bridge.missingCpuFeatures).
 *
 * Setup cannot be finished on such a phone, because it needs firmware and installing firmware
 * needs the core, so the app used to stop at that step. Joining a friend's game needs none of it:
 * the viewer is WebRTC and Android's own decoder, and every ARMv8.1 instruction outside the core
 * sits in a helper that checks the CPU first and falls back. So the app opens on [UnsupportedCpuScreen]
 * instead of setup, and from there on the join screen.
 *
 * First wanted for an Exynos 7885 phone (Cortex-A73/A53), 12-11.
 */
object RemotePlayOnly {
    private const val FILE = "remoteplay"
    private const val KEY = "remotePlayOnly"

    /** The CPU cannot run games. Checked on every launch, so a backup restored here still lands right. */
    val cpuCannotRunGames: Boolean get() = Rpcs3Bridge.missingCpuFeatures.isNotEmpty()

    /** The player chose remote play only. Meaningful only while [cpuCannotRunGames]. */
    val chosen = mutableStateOf(false)

    fun load(context: Context) {
        chosen.value = cpuCannotRunGames &&
            context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE).getBoolean(KEY, false)
    }

    fun choose(context: Context) {
        context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)
            .edit().putBoolean(KEY, true).apply()
        chosen.value = true
    }
}

/** Says why this phone cannot run games and offers remote play only. Shown in place of setup. */
@Composable
fun UnsupportedCpuScreen(onRemotePlay: () -> Unit) {
    val missing = Rpcs3Bridge.missingCpuFeatures.joinToString(", ")
    ArmsBackdrop {
        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
            ArmsTopBar(title = str("cpu.unsupported.title"))
            Column(
                Modifier.padding(horizontal = 8.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                GlassPanel(Modifier.fillMaxWidth()) {
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(str("cpu.unsupported.body"), style = MaterialTheme.typography.bodyMedium)
                        Text(
                            str("cpu.unsupported.missing").replace("%s", missing),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                GlassPanel(Modifier.fillMaxWidth()) {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(
                            str("cpu.unsupported.remoteTitle"),
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.Bold,
                        )
                        Text(
                            str("cpu.unsupported.remoteBody"),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Button(
                            onClick = onRemotePlay,
                            modifier = Modifier.controllerFocusable("cpu.unsupported.remotePlay", onConfirm = onRemotePlay),
                        ) { Text(str("cpu.unsupported.remoteButton")) }
                    }
                }
            }
        }
    }
}

/**
 * An ARMv8.2 build installed on a CPU without dot product (Rpcs3Bridge.needsLegacyBuild). Shown in
 * place of everything else until the player installs the legacy build or chooses to go on anyway.
 */
object LegacyBuildNotice {
    private const val FILE = "remoteplay"
    private const val KEY = "legacyBuildIgnored"
    const val RELEASES_URL = "https://github.com/ARMSX2/ARMSX3/releases/latest"

    /** Still showing: this phone needs the legacy build and the player has not chosen to go on. */
    val showing = mutableStateOf(false)

    fun load(context: Context) {
        showing.value = Rpcs3Bridge.needsLegacyBuild &&
            !context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE).getBoolean(KEY, false)
    }

    fun continueAnyway(context: Context) {
        context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)
            .edit().putBoolean(KEY, true).apply()
        showing.value = false
    }
}

/** Says this phone needs the legacy build and links to it. */
@Composable
fun NeedsLegacyBuildScreen(onOpenReleases: () -> Unit, onContinue: () -> Unit) {
    ArmsBackdrop {
        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
            ArmsTopBar(title = str("cpu.legacy.title"))
            Column(
                Modifier.padding(horizontal = 8.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                GlassPanel(Modifier.fillMaxWidth()) {
                    Text(str("cpu.legacy.body"), style = MaterialTheme.typography.bodyMedium)
                }
                GlassPanel(Modifier.fillMaxWidth()) {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(
                            str("cpu.legacy.howTitle"),
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.Bold,
                        )
                        Text(
                            str("cpu.legacy.howBody"),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Button(
                            onClick = onOpenReleases,
                            modifier = Modifier.controllerFocusable("cpu.legacy.download", onConfirm = onOpenReleases),
                        ) { Text(str("cpu.legacy.download")) }
                        androidx.compose.material3.TextButton(
                            onClick = onContinue,
                            modifier = Modifier.controllerFocusable("cpu.legacy.continue", onConfirm = onContinue),
                        ) { Text(str("cpu.legacy.continue")) }
                    }
                }
            }
        }
    }
}
