package com.armsx2.ui.xmb

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.platform.LocalContext
import com.armsx2.DriverUpdateOffer
import com.armsx2.DriverUpdateOffer.Stage
import com.armsx2.i18n.I18n
import com.armsx2.ui.common.packDetail
import kotlinx.coroutines.delay

/**
 * The driver offer after an app update ([DriverUpdateOffer]) in XMB Mode, in the XMB's own dialog:
 * what is offered and what is in use now, Download or Not now; a note while it installs; then that
 * it is installed, or that it failed with Try again. The library's panel (DriverUpdateOverlay)
 * stands aside while XMB Mode is on. Waits for the XMB to be free (no panel or other dialog open).
 */
/** The "installing" note while it is up, which the result replaces rather than waits behind. */
private var installingNote: XmbController.Dialog? = null

@Composable
fun XmbDriverOffer() {
    val offer = DriverUpdateOffer.pending.value
    val context = LocalContext.current
    LaunchedEffect(offer?.stage, offer?.pack) {
        val o = offer ?: return@LaunchedEffect
        var c = XmbDialogs.target()
        while (c == null || (c.dialog != null && c.dialog !== installingNote)) {
            delay(250)
            if (DriverUpdateOffer.pending.value?.stage != o.stage) return@LaunchedEffect
            c = XmbDialogs.target()
        }
        if (o.stage != Stage.Installing) installingNote = null
        when (o.stage) {
            Stage.Offer, Stage.Failed -> {
                val message = buildList {
                    add(I18n.get(if (o.upgrade) "driverOffer.title.update" else "driverOffer.title.switch"))
                    add(
                        if (o.upgrade) I18n.get("driverOffer.body.update").format(com.armsx2.CustomDriver.offerName(o.pack.source))
                        else I18n.get("driverOffer.body.switch"),
                    )
                    add(I18n.get("driverOffer.current").format(o.currentName ?: I18n.get("driverOffer.systemDriver")))
                    add(o.pack.title.ifBlank { o.pack.assetName })
                    o.packDetail().takeIf { it.isNotBlank() }?.let(::add)
                    if (o.stage == Stage.Failed) add(I18n.get("driverOffer.failed"))
                    add(I18n.get("driverOffer.skipHint"))
                }.joinToString("\n")
                c.dialog = XmbController.Dialog(
                    message,
                    listOf(
                        XmbOption(I18n.get(if (o.stage == Stage.Failed) "driverOffer.retry" else "driverOffer.download")) {
                            DriverUpdateOffer.install(context)
                        },
                        XmbOption(I18n.get("driverOffer.notNow")) { DriverUpdateOffer.decline() },
                    ),
                    focus = 0,
                    onDismiss = { DriverUpdateOffer.decline() },
                )
                XmbSounds.play(XmbSounds.Sfx.OPTION)
            }
            // No buttons: it closes itself when the install ends, and backing out of it only hides
            // it (the install carries on and its result is shown).
            Stage.Installing -> {
                val note = XmbController.Dialog(
                    I18n.get("driverOffer.installing") + "\n" + o.pack.title.ifBlank { o.pack.assetName },
                    emptyList(),
                )
                installingNote = note
                c.dialog = note
            }
            Stage.Installed -> c.dialog = XmbController.Dialog(
                I18n.get("driverOffer.installed"),
                listOf(XmbOption(XmbText.get("explore_plugin_full", "msg_ok", I18n.get("xmb.ok"))) { DriverUpdateOffer.close() }),
                onDismiss = { DriverUpdateOffer.close() },
            )
        }
    }
}
