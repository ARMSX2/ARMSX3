package com.armsx2.ui.emulation

import androidx.compose.runtime.Composable
import com.armsx2.config.Settings
import com.armsx2.i18n.str

/**
 * ZeroFG frame generation in the pause menu and the in-game XMB, above the experimental one (see
 * ZeroFgSection). Switched on or off here, it applies to the running game at once.
 */
@Composable
internal fun ZeroFgCard(settings: Settings, viewModel: EmulationMenuViewModel) {
    val zeroFg = settings.ps3.zeroFg
    val options = listOf(str("perf.zerofg.off"), "x2", "x3", "x4")
    val select: (Int) -> Unit = { v -> viewModel.updateSettings { it.copy(ps3 = it.ps3.copy(zeroFg = v)) } }
    SectionCard(str("perf.zerofg.title")) {
        // In the in-game XMB the card is a list: the setting carries its description itself.
        com.armsx2.ui.xmb.LocalXmbCollector.current?.let { c ->
            com.armsx2.ui.xmb.XmbCollected(
                c,
                com.armsx2.ui.xmb.XmbNode.Setting(
                    key = "ingame.zerofg",
                    title = str("perf.zerofg.label"),
                    icon = c.icon,
                    editor = com.armsx2.ui.xmb.XmbEditor.Choice(options, { zeroFg.coerceIn(0, 3) }) { i -> select(i) },
                    value = { options.getOrElse(zeroFg) { zeroFg.toString() } },
                    description = str("perf.zerofg.description"),
                ),
            )
            return@SectionCard
        }
        HorizontalOptions(
            title = str("perf.zerofg.label"),
            options = options.mapIndexed { index, label -> index to label },
            selected = zeroFg,
            onSelect = select,
        )
    }
}
