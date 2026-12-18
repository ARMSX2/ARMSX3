package com.armsx2.ui.emulation

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import com.armsx2.i18n.str
import com.armsx2.runtime.AynClocks
import com.armsx2.runtime.TvMode

/**
 * Underclocking in the pause menu's Performance tab and the in-game XMB, above frame generation,
 * laid out as the frame generation card is. It sets the setting in use now: the TV's while ARMSX3
 * is on a TV, the handheld's otherwise. Without the firmware's clock service it says why instead.
 */
@Composable
internal fun UnderclockCard() {
    val onTv = TvMode.active.value || TvMode.appOnTv
    val title = str(if (onTv) "underclock.tvMode.label" else "underclock.mode.label")
    if (!AynClocks.supported) {
        val why = str("underclock.unavailable")
        val unsupported = str("underclock.unsupported")
        SectionCard(title) {
            com.armsx2.ui.xmb.LocalXmbCollector.current?.let { c ->
                com.armsx2.ui.xmb.XmbCollected(
                    c,
                    com.armsx2.ui.xmb.XmbNode.Setting(
                        key = "ingame.underclock",
                        title = title,
                        icon = c.icon,
                        editor = com.armsx2.ui.xmb.XmbEditor.Choice(listOf(unsupported), { 0 }) { },
                        value = { unsupported },
                        description = why,
                    ),
                )
                return@SectionCard
            }
            Text(why, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        return
    }
    val options = listOf(
        str("underclock.off"), str("underclock.light"), str("underclock.medium"),
        str("underclock.strong"), str("underclock.auto"),
    )
    val current = if (onTv) AynClocks.tvMode.intValue else AynClocks.mode.intValue
    val select: (Int) -> Unit = { i -> if (onTv) AynClocks.setTvMode(i) else AynClocks.setMode(i) }
    val desc = str(if (onTv) "underclock.tvMode.desc" else "underclock.mode.desc")
    SectionCard(title) {
        // In the in-game XMB the card is a list: the setting carries its description itself.
        com.armsx2.ui.xmb.LocalXmbCollector.current?.let { c ->
            com.armsx2.ui.xmb.XmbCollected(
                c,
                com.armsx2.ui.xmb.XmbNode.Setting(
                    key = "ingame.underclock",
                    title = title,
                    icon = c.icon,
                    editor = com.armsx2.ui.xmb.XmbEditor.Choice(options, { current.coerceIn(0, options.size - 1) }) { i -> select(i) },
                    value = { options.getOrElse(current) { "" } },
                    description = desc,
                ),
            )
            return@SectionCard
        }
        HorizontalOptions(
            title = title,
            options = options.mapIndexed { index, label -> index to label },
            selected = current,
            onSelect = select,
        )
    }
}
