package com.armsx2.ui.common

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
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.armsx2.DriverUpdateOffer
import com.armsx2.DriverUpdateOffer.Stage
import com.armsx2.i18n.str
import com.armsx2.ui.settings.SettingsControllerNav

/**
 * The driver offer [DriverUpdateOffer] makes after an app update, as a modal over the library.
 * Ported from ARMSX2 (bmdhacks, 9068051d4d), drawn the way [ConfirmOverlay] draws so the pad drives it.
 *
 * The primary button keeps one nav id through every stage, so the selection stays on it while the
 * download runs and lands on OK when it is done. "Not now" goes away once the download starts,
 * and the modal cannot be dismissed until it finishes. In XMB Mode the XMB's own dialog makes the
 * offer instead (XmbDriverOffer).
 */
@Composable
fun DriverUpdateOverlay() {
    if (com.armsx2.ui.xmb.XmbMode.active.value) return
    val offer = DriverUpdateOffer.pending.value ?: return
    val context = LocalContext.current
    val layer = "driver-update-offer"
    val primary = {
        when (offer.stage) {
            Stage.Offer, Stage.Failed -> DriverUpdateOffer.install(context)
            Stage.Installed -> DriverUpdateOffer.close()
            Stage.Installing -> {}
        }
    }
    val dismiss = {
        when (offer.stage) {
            Stage.Installing -> {}
            Stage.Installed -> DriverUpdateOffer.close()
            else -> DriverUpdateOffer.decline()
        }
    }
    androidx.activity.compose.BackHandler(enabled = offer.stage != Stage.Installing) { dismiss() }
    DisposableEffect(layer) {
        val previous = SettingsControllerNav.activeLayer.value
        SettingsControllerNav.activeLayer.value = layer
        SettingsControllerNav.clearSelection()
        onDispose {
            SettingsControllerNav.activeLayer.value = previous
            SettingsControllerNav.clearSelection()
        }
    }
    LaunchedEffect(layer) {
        var attempts = 0
        while (!SettingsControllerNav.selectById("$layer.primary") && attempts < 10) {
            attempts++
            withFrameNanos {}
        }
    }
    Box(
        Modifier
            .fillMaxSize()
            .background(Color.Black.copy(alpha = 0.62f))
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                onClick = dismiss,
            ),
        contentAlignment = Alignment.Center,
    ) {
        Surface(
            modifier = Modifier
                .padding(24.dp)
                .widthIn(max = 460.dp)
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
                    str(if (offer.upgrade) "driverOffer.title.update" else "driverOffer.title.switch"),
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                )
                Spacer(Modifier.height(8.dp))
                Column(
                    Modifier
                        .heightIn(max = 340.dp)
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Text(
                        if (offer.upgrade) str("driverOffer.body.update").format(com.armsx2.CustomDriver.offerName(offer.pack.source))
                        else str("driverOffer.body.switch"),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Text(
                        str("driverOffer.current").format(offer.currentName ?: str("driverOffer.systemDriver")),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    PackCard(offer)
                    when (offer.stage) {
                        Stage.Failed -> Text(str("driverOffer.failed"), color = MaterialTheme.colorScheme.error)
                        Stage.Installed -> Text(str("driverOffer.installed"), color = MaterialTheme.colorScheme.primary)
                        else -> {}
                    }
                    if (offer.stage == Stage.Offer || offer.stage == Stage.Failed) {
                        Text(
                            str("driverOffer.skipHint"),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                Spacer(Modifier.height(18.dp))
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                    if (offer.stage == Stage.Offer || offer.stage == Stage.Failed) {
                        ConfirmButton(
                            label = str("driverOffer.notNow"),
                            id = "$layer.decline",
                            layer = layer,
                            onClick = { DriverUpdateOffer.decline() },
                            container = MaterialTheme.colorScheme.surfaceVariant,
                            content = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Spacer(Modifier.width(10.dp))
                    }
                    ConfirmButton(
                        label = when (offer.stage) {
                            Stage.Offer -> str("driverOffer.download")
                            Stage.Failed -> str("driverOffer.retry")
                            Stage.Installing -> str("driverOffer.installing")
                            Stage.Installed -> str("action.ok")
                        },
                        id = "$layer.primary",
                        layer = layer,
                        onClick = primary,
                        container = MaterialTheme.colorScheme.primaryContainer,
                        content = MaterialTheme.colorScheme.onPrimaryContainer,
                    )
                }
            }
        }
    }
}

/** What the offer's pack is: its name, then source, tag and size, as the driver list shows them. */
internal fun DriverUpdateOffer.Offer.packDetail(): String {
    val megabytes = pack.sizeBytes / (1024.0 * 1024.0)
    return listOf(pack.source, pack.tagName, if (pack.sizeBytes > 0) "%.0f MB".format(megabytes) else "")
        .filter(String::isNotBlank).joinToString(" · ")
}

@Composable
private fun PackCard(offer: DriverUpdateOffer.Offer) {
    val detail = offer.packDetail()
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.74f),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.36f)),
    ) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(offer.pack.title.ifBlank { offer.pack.assetName }, style = MaterialTheme.typography.titleSmall)
            if (detail.isNotBlank()) {
                Text(detail, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}
