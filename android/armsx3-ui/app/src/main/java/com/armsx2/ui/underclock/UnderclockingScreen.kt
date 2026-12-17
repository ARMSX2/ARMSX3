package com.armsx2.ui.underclock

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.widget.Toast
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.armsx2.i18n.I18n
import com.armsx2.i18n.str
import com.armsx2.ui.common.ArmsTopBar
import com.armsx2.ui.common.RoundAction
import com.armsx2.ui.settings.controllerFocusable

internal const val CLUSTERTUNE_URL = "https://github.com/AurelioB/ClusterTune"

/**
 * Underclocking (AynClocks) and TV mode, then ClusterTune for finer control.
 *
 * The clock rows show only on a handheld whose firmware has the clock service (most AYN and
 * Retroid ones); elsewhere the page says so and points to ClusterTune, which can use root.
 */
@Composable
fun UnderclockingScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    val open = { openExternalUrl(context, CLUSTERTUNE_URL) }

    Column(Modifier.fillMaxSize()) {
        ArmsTopBar(
            title = str("underclock.title"),
            leading = { RoundAction("←", str("action.back"), onBack) },
        )

        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Spacer(Modifier.height(4.dp))
            val clocks = com.armsx2.runtime.AynClocks.supported
            val modes = listOf(
                str("underclock.off"), str("underclock.light"), str("underclock.medium"),
                str("underclock.strong"), str("underclock.auto"),
            )
            // Shown either way; greyed out and locked where the firmware has no clock service.
            val unsupported = str("underclock.unsupported")
            CycleRow("underclock.mode", str("underclock.mode.label"), com.armsx2.runtime.AynClocks.modeDescription(),
                if (clocks) modes[com.armsx2.runtime.AynClocks.mode.intValue] else unsupported, enabled = clocks) {
                com.armsx2.runtime.AynClocks.setMode((com.armsx2.runtime.AynClocks.mode.intValue + 1) % modes.size)
            }
            CycleRow("underclock.tvMode", str("underclock.tvMode.label"), str("underclock.tvMode.desc"),
                if (clocks) modes[com.armsx2.runtime.AynClocks.tvMode.intValue] else unsupported, enabled = clocks) {
                com.armsx2.runtime.AynClocks.setTvMode((com.armsx2.runtime.AynClocks.tvMode.intValue + 1) % modes.size)
            }
            CycleRow("underclock.notices", str("underclock.notices.label"), str("underclock.notices.desc"),
                if (!clocks) str("underclock.unsupported") else if (com.armsx2.runtime.AynClocks.notices.value) str("tvmode.on") else str("tvmode.off"),
                enabled = clocks) {
                com.armsx2.runtime.AynClocks.setNotices(!com.armsx2.runtime.AynClocks.notices.value)
            }
            if (!clocks) Card(str("underclock.unavailable"))
            CycleRow("tvmode", str("tvmode.label"), str("tvmode.desc"),
                if (com.armsx2.runtime.TvMode.enabled.value) str("tvmode.on") else str("tvmode.off")) {
                com.armsx2.runtime.TvMode.setEnabled(!com.armsx2.runtime.TvMode.enabled.value)
            }
            Spacer(Modifier.height(4.dp))
            Card(str("underclock.body"))
            Button(
                onClick = open,
                modifier = Modifier
                    .fillMaxWidth()
                    .controllerFocusable("underclock.open", onConfirm = open),
            ) { Text(str("underclock.open")) }
            Card(str("underclock.note"))
            Spacer(Modifier.height(12.dp))
        }
    }
}

/** A setting that steps to its next value on a tap or Cross. */
@Composable
private fun CycleRow(key: String, title: String, description: String, value: String, enabled: Boolean = true, next: () -> Unit) {
    val step = { if (enabled) next() }
    Surface(
        onClick = step,
        enabled = enabled,
        modifier = Modifier.fillMaxWidth()
            .controllerFocusable(key, onConfirm = step)
            .then(if (enabled) Modifier else Modifier.alpha(0.45f)),
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.4f)),
    ) {
        Column(Modifier.padding(horizontal = 14.dp, vertical = 12.dp)) {
            androidx.compose.foundation.layout.Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = androidx.compose.ui.Alignment.CenterVertically,
            ) {
                Text(title, style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.weight(1f))
                Text(value, style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.primary)
            }
            Text(description, style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 4.dp))
        }
    }
}

@Composable
private fun Card(text: String) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.4f)),
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurface,
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
        )
    }
}

// Opened the way the drawer opens its links: launch and catch the miss. LocalUriHandler rethrows
// ActivityNotFoundException as IllegalArgumentException, and a resolveActivity() pre-check is
// filtered by package visibility and can read null for a link that would open.
private fun openExternalUrl(context: Context, url: String) {
    try {
        context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
    } catch (_: ActivityNotFoundException) {
        Toast.makeText(context, I18n.get("about.openFailed"), Toast.LENGTH_LONG).show()
    }
}
