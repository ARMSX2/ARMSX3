package com.armsx2.ui.emulation

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import com.armsx2.config.Settings
import com.armsx2.i18n.I18n
import com.armsx2.input.ControllerMappings
import com.armsx2.runtime.MainActivityRuntime
import com.armsx2.ui.InGameOverlay
import com.armsx2.ui.achievements.AchievementItem
import com.armsx2.ui.achievements.parseAchievementItems
import com.armsx3.NativeApp

enum class EmulationMenuTab(val titleKey: String) {
    Session("games.info.inGameMenu.title"),
    Graphics("tab.renderer"),
    Fixes("tab.fixes"),
    Performance("tab.performance"),
    Controls("tab.controls"),
    Options("action.settings"),
    Achievements("ra.title"),
    // ARMSX3's answer to the (hidden) Achievements tab: the RUNNING game's real PS3
    // trophies, read from RPCS3's own dev_hdd0 trophy data.
    Trophies("trophies.title"),
    // No Friends tab. It lived at the end of a rail that scrolls, so reaching it meant knowing it
    // was there and then hunting for it — it is a header button with its own overlay instead.
    ;

    companion object {
        /**
         * ARMSX3: tabs actually shown. Achievements is hidden because
         * RetroAchievements has no PS3 support at all, so the pane could
         * only ever be empty. The enum value stays so the exhaustive
         * `when` branches over this type keep compiling.
         */
        val visible: List<EmulationMenuTab>
            get() {
                // A Namco arcade board has no PS3 trophies, so the tab is PS3 games' only.
                val arcade = com.armsx3.ArcadeGames.running()
                return entries.filter { it != Achievements && !(arcade && it == Trophies) }
            }
    }
}

data class EmulationMenuUiState(
    val tab: EmulationMenuTab = EmulationMenuTab.Session,
    val selectedAction: Int = 0,
    val saveSlot: Int = 0,
    val settings: Settings = Settings(),
    val touchControlsVisible: Boolean = true,
    val rumbleEnabled: Boolean = true,
    val hardcore: Boolean = false,
    // Non-null while the hardcore confirm dialog is up; holds the target state.
    val pendingHardcore: Boolean? = null,
    val achievementSummary: String = I18n.get("ra.status.noAchievements.title"),
    // RA account line for the pause-menu panel (empty / 0 when not logged in).
    val raUserName: String = "",
    val raScore: Long = 0,
    val raSoftcoreScore: Long = 0,
    val raAvatarUrl: String = "",
    val achievements: List<AchievementItem> = emptyList(),
    // RetroAchievements rich-presence line ("what you're doing right now"); shown in the
    // pause-menu header when a set is loaded. Empty when RA is off / no set.
    val richPresence: String = "",
    // Current boot ELF CRC — the value that goes in a <SERIAL>_<CRC>.pnach filename.
    val gameCRC: String = "",
)

class EmulationMenuViewModel(application: Application) : AndroidViewModel(application) {
    var state = androidx.compose.runtime.mutableStateOf(EmulationMenuUiState())
        private set

    var dismissHandler: (() -> Unit)? = null

    fun load(initialTab: EmulationMenuTab?) {
        val settings = InGameOverlay.settingsState.value
        // The native JSON emits the unlock list under "items"; count from that rather
        // than the non-existent "unlocked"/"total" keys the old code read (which always
        // fell through to rich presence). Fall back to rich presence when no set loaded.
        val raJson = runCatching { NativeApp.getAchievementsJSON().orEmpty() }.getOrDefault("")
        val items = runCatching { parseAchievementItems(raJson) }.getOrDefault(emptyList())
        val raRoot = runCatching { org.json.JSONObject(raJson) }.getOrNull()
        val richPresence = runCatching { NativeApp.getRichPresence().orEmpty() }.getOrDefault("")
        // Cheap: getGameCRC is a plain read of VMManager::GetCurrentCRC(), and with no VM it
        // reports 00000000 — which the filter below drops rather than showing as a real CRC.
        val gameCRC = runCatching { NativeApp.getGameCRC().orEmpty().trim().uppercase() }
            .getOrDefault("")
            .takeIf { it.matches(com.armsx2.DiscIdentity.CRC_PATTERN) && it != "00000000" }
            .orEmpty()
        val summary = if (items.isNotEmpty()) {
            "${items.count { it.unlocked }} / ${items.size}"
        } else {
            richPresence.ifBlank { I18n.get("ra.status.noAchievements.title") }
        }
        state.value = state.value.copy(
            // A tab left over from a PS3 game may be hidden for an arcade one.
            tab = (initialTab ?: state.value.tab).takeIf { it in EmulationMenuTab.visible } ?: EmulationMenuTab.Session,
            selectedAction = 0,
            saveSlot = MainActivityRuntime.currentSaveSlot.value,
            settings = settings,
            touchControlsVisible = com.armsx2.ui.touch.TouchControls.visible.value,
            rumbleEnabled = ControllerMappings.rumbleEnabled(),
            hardcore = runCatching { NativeApp.isHardcoreMode() }.getOrDefault(false),
            achievementSummary = summary,
            raUserName = raRoot?.optString("userName").orEmpty(),
            raScore = (raRoot?.optLong("score") ?: 0L).coerceAtLeast(0),
            raSoftcoreScore = (raRoot?.optLong("softcoreScore") ?: 0L).coerceAtLeast(0),
            raAvatarUrl = raRoot?.optString("avatarUrl").orEmpty(),
            achievements = items,
            richPresence = richPresence,
            gameCRC = gameCRC,
        )
    }

    fun selectTab(tab: EmulationMenuTab) {
        // Nav tick when flipping to a different in-game menu tab (bumpers via cycleTab, or a tap).
        if (tab != state.value.tab) com.armsx2.MenuSfx.play(com.armsx2.MenuSfx.Event.NAV)
        state.value = state.value.copy(tab = tab, selectedAction = 0)
        com.armsx2.ui.MenuPlace.note(tab, inContent = false, controlId = null)
    }

    fun cycleTab(delta: Int) {
        val tabs = EmulationMenuTab.visible
        val current = tabs.indexOf(state.value.tab)
        selectTab(tabs[(current + delta).floorMod(tabs.size)])
    }

    fun moveSelection(delta: Int) {
        val max = actionCount(state.value.tab) - 1
        val before = state.value.selectedAction
        val next = (before + delta).coerceIn(0, max.coerceAtLeast(0))
        if (next != before) com.armsx2.MenuSfx.play(com.armsx2.MenuSfx.Event.NAV)
        state.value = state.value.copy(selectedAction = next)
    }

    /**
     * The Session actions as SessionPane last drew them, so a pad press runs exactly what is on
     * screen. Not a fixed list: Swap Disc is there only while the running game can take a swap,
     * which moves Close along by one. A hardcoded index-to-action table here could not follow that,
     * and the last time one drifted from the pane every press ran its neighbour's action.
     */
    var sessionActions: List<() -> Unit> = emptyList()

    fun selectAction(index: Int) {
        state.value = state.value.copy(selectedAction = index)
    }

    fun activateSelection() {
        when (state.value.tab) {
            EmulationMenuTab.Session -> sessionActions.getOrNull(state.value.selectedAction)?.invoke()
            // RPCS3 has Vulkan, OpenGL and Null -- there is no PS3 software
            // rasteriser, and "auto" resolved to Vulkan anyway, so the old
            // four-entry grid had two entries doing the same thing and one
            // doing nothing.
            EmulationMenuTab.Graphics -> when (state.value.selectedAction) {
                0 -> setRenderer("vulkan")
                1 -> setRenderer("opengl")
            }
            // Fixes is a registry-driven pane (its controls self-navigate), so it has
            // no discrete action grid — nothing to activate here.
            EmulationMenuTab.Fixes -> Unit
            EmulationMenuTab.Performance -> when (state.value.selectedAction) {
                0 -> updateSettings { it.copy(frameLimitEnable = !it.frameLimitEnable) }
                1 -> setSpeed(it = state.value.settings.ps3.clocksScale + 5)
                2 -> setFrameSkip((state.value.settings.frameSkip + 1) % 6)
            }
            EmulationMenuTab.Controls -> when (state.value.selectedAction) {
                0 -> editTouchControls()
                1 -> toggleTouchControls()
            }
            // The PNACH patch/cheat/widescreen/no-interlacing toggles that were
            // here are PCSX2 features. RPCS3's equivalents are core accuracy
            // switches, which are the ones actually worth flipping mid-session.
            EmulationMenuTab.Options -> when (state.value.selectedAction) {
                0 -> updateSettings { it.copy(ps3 = it.ps3.copy(spuLoopDetection = !it.ps3.spuLoopDetection)) }
                1 -> updateSettings { it.copy(ps3 = it.ps3.copy(accurateSpuDma = !it.ps3.accurateSpuDma)) }
                2 -> updateSettings { it.copy(ps3 = it.ps3.copy(strictRendering = !it.ps3.strictRendering)) }
                3 -> updateSettings { it.copy(ps3 = it.ps3.copy(multithreadedRsx = !it.ps3.multithreadedRsx)) }
            }
            EmulationMenuTab.Achievements -> when (state.value.selectedAction) {
                0 -> requestToggleHardcore()
                1 -> openAchievements()
            }
            EmulationMenuTab.Trophies -> when (state.value.selectedAction) {
                0 -> openTrophies()
            }
        }
    }

    fun resume() {
        dismissHandler?.invoke() ?: resumeImmediately()
    }

    fun resumeImmediately() {
        InGameOverlay.toggle()
    }

    /**
     * Item 3: the in-game compact menu only exposes a reduced set of settings. This opens the
     * FULL per-game settings (every category — OSD, Skins, Audio, Hotkeys, Network, Recompiler,
     * ...) over the running game via the app-nav's showLibrary layer, scoped to the current game.
     * Changes live-apply through the settings system while the VM is running.
     */
    fun openFullSettings() = com.armsx2.ui.WindowImpl.openInGameScreen(com.armsx2.ui.InGameScreen.Settings)

    /**
     * All Core Settings, scoped to the running title. The screen was reachable only from the
     * library drawer, which is global, so the one place where a core node is worth touching at
     * all (a game that needs it, while that game is loaded) was also the one place it could not
     * be set without setting it for everything else.
     */
    fun openCoreSettings() = com.armsx2.ui.WindowImpl.openInGameScreen(com.armsx2.ui.InGameScreen.CoreSettings)

    /** In-game access to the manager screens the library drawer exposes.
     *
     *  Memory cards and the PNACH patch manager are gone: both are PS2 concepts with no PS3
     *  counterpart -- save data lives on the HDD, and RPCS3 patches are hash-addressed entries
     *  in patch.yml, which Ps3PatchesTab already drives. Neither had a caller left. */
    fun openControlsManager() = com.armsx2.ui.WindowImpl.openInGameScreen(com.armsx2.ui.InGameScreen.Controls)

    fun openTextures() = com.armsx2.ui.WindowImpl.openInGameScreen(com.armsx2.ui.InGameScreen.Textures)

    fun openSkins() = com.armsx2.ui.WindowImpl.openInGameScreen(com.armsx2.ui.InGameScreen.Skins)

    fun openHotkeys() = com.armsx2.ui.WindowImpl.openInGameScreen(com.armsx2.ui.InGameScreen.Hotkeys)

    fun saveState() {
        MainActivityRuntime.instance?.saveState()
    }

    fun loadState() {
        // Resume/dismiss only after the state has actually loaded (avoids the race
        // where the menu resumed the VM before the load landed).
        MainActivityRuntime.instance?.loadState { resume() }
    }

    fun previousSlot() = setSaveSlot((state.value.saveSlot - 1).floorMod(10))

    fun nextSlot() = setSaveSlot((state.value.saveSlot + 1) % 10)

    fun setSaveSlot(slot: Int) {
        val normalized = slot.coerceIn(0, 9)
        MainActivityRuntime.currentSaveSlot.value = normalized
        state.value = state.value.copy(saveSlot = normalized)
    }

    fun setRenderer(renderer: String) {
        updateSettings { it.copy(renderer = renderer) }
        MainActivityRuntime.renderer.value = renderer
        when (renderer) {
            "vulkan" -> MainActivityRuntime.renderVulkan()
            "opengl" -> MainActivityRuntime.renderOpenGL()
            "software" -> MainActivityRuntime.renderSoftware()
            else -> NativeApp.renderAuto()
        }
    }

    fun setUpscale(value: Float) {
        // Allow sub-native (0.25x–0.75x, issue #207) — the in-game menu offers them via
        // UPSCALE_OPTIONS, so don't clamp them up to Native like the old 1f floor did (that
        // made every below-Native pick silently apply as Native). Matches the settings tab.
        val normalized = value.coerceIn(0.25f, 8f)
        updateSettings { it.copy(upscaleFloat = normalized) }
        MainActivityRuntime.upscale.value = normalized
        NativeApp.renderUpscalemultiplier(normalized)
    }

    fun setAspectRatio(value: Int) = updateSettings { it.copy(aspectRatio = value.coerceIn(0, 3)) }

    fun setTextureFiltering(value: Int) = updateSettings { it.copy(textureFiltering = value.coerceIn(0, 3)) }

    fun setBlending(value: Int) = updateSettings { it.copy(accurateBlendingUnit = value.coerceIn(0, 5)) }

    fun setTexturePreloading(value: Int) = updateSettings { it.copy(texturePreloading = value.coerceIn(0, 2)) }

    // Upper bound MUST track the highest GSHardwareDownloadMode (5 = Asynchronous). At 4 this
    // silently clamped a tap on "Async" down to Disabled, so the option could never be selected
    // and quietly picked a different mode instead.
    fun setHardwareDownloadMode(value: Int) = updateSettings { it.copy(hardwareDownloadMode = value.coerceIn(0, 5)) }

    fun setEeCycleRate(value: Int) = updateSettings { it.copy(eeCycleRate = value.coerceIn(-3, 3)) }

    fun setEeCycleSkip(value: Int) = updateSettings { it.copy(eeCycleSkip = value.coerceIn(0, 3)) }

    /** The Speed Limit % row: Emulated Clock Speed (Core@@Clocks scale), on the next boot. */
    fun setSpeed(it: Int) = updateSettings { settings -> settings.copy(ps3 = settings.ps3.copy(clocksScale = it.coerceIn(10, 300))) }

    fun setFpsLimit(value: Int) = updateSettings { it.copy(fpsLimit = value.coerceIn(-1, 240)) } // -1 = PS3 native pacing

    fun setFrameSkip(value: Int) = updateSettings { it.copy(frameSkip = value.coerceIn(0, 5)) }

    fun setVolume(value: Int) = updateSettings { it.copy(audioVolume = value.coerceIn(0, 200)) }

    fun setAudioBuffer(value: Int) = updateSettings { it.copy(audioBufferMs = value.coerceIn(10, 200)) }

    /** Universal on-screen-display toggle (old-UI style): flips the perf stats as a
     *  group; the granular per-stat toggles stay in All Settings. Notifications are
     *  left alone so achievement/message popups aren't affected. */
    // The one-tap OSD master mirrors what refresh showed by default: FPS/VPS, speed,
    // the EE/GS/VU/GPU perf lines, resolution, GS + GPU pipeline stats, frame times,
    // the hardware-info line, and the "ARMSX2 <version>" banner. Granular control of
    // each stays in All Settings; the bottom Settings-summary / Inputs overlays are
    // left out so this can't force those debug strips on.
    fun setOsdMaster(enabled: Boolean) = updateSettings {
        it.copy(
            osdShowFps = enabled,
            osdShowVps = enabled,
            osdShowSpeed = enabled,
            osdShowCpu = enabled,
            osdShowGpu = enabled,
            osdShowResolution = enabled,
            osdShowGsStats = enabled,
            osdShowFrameTimes = enabled,
            osdShowHardwareInfo = enabled,
            osdShowGpuStats = enabled,
            osdShowVersion = enabled,
        )
    }

    /** Simple OSD: just the FPS/VPS counter, none of the verbose CPU/GPU/GS/frame-time/
     *  hardware lines. Mutually exclusive with the full OSD through the shared osdShow*
     *  fields — the menu reads "FPS on + everything-else off" as the simple state. */
    fun setOsdSimple(enabled: Boolean) = updateSettings {
        it.copy(
            osdShowFps = enabled,
            osdShowVps = false,
            osdShowSpeed = false,
            osdShowCpu = false,
            osdShowGpu = false,
            osdShowResolution = false,
            osdShowGsStats = false,
            osdShowFrameTimes = false,
            osdShowHardwareInfo = false,
            osdShowGpuStats = false,
            osdShowVersion = false,
        )
    }

    fun setRumble(enabled: Boolean) {
        ControllerMappings.setRumbleEnabled(enabled)
        NativeApp.sRumbleEnabled = enabled
        state.value = state.value.copy(rumbleEnabled = enabled)
    }


    fun editTouchControls() {
        dismissHandler = null
        InGameOverlay.editTouchLayout()
    }

    fun toggleTouchControls() {
        val enabled = !state.value.touchControlsVisible
        com.armsx2.ui.touch.TouchControls.visible.value = enabled
        state.value = state.value.copy(touchControlsVisible = enabled)
    }

    // Hardcore toggle is confirmed (both directions): enabling restarts the game and
    // disables save states/cheats; disabling drops to casual so unlocks stop counting.
    fun requestToggleHardcore() {
        state.value = state.value.copy(pendingHardcore = !state.value.hardcore)
    }

    fun confirmToggleHardcore() {
        val target = state.value.pendingHardcore ?: return
        NativeApp.setHardcoreMode(target)
        state.value = state.value.copy(hardcore = target, pendingHardcore = null)
        // Enabling hardcore only takes hold on a system reset, and the VM is paused
        // behind this menu — so the native "will be enabled on system reset" toast
        // just sits there. Reboot now so "Enable & restart" actually restarts.
        // (Disabling stays live — casual mode applies immediately.)
        if (target) MainActivityRuntime.restart()
    }

    fun cancelToggleHardcore() {
        state.value = state.value.copy(pendingHardcore = null)
    }

    /** Open the full RetroAchievements screen (list + options) over the paused game. */
    fun openAchievements() = com.armsx2.ui.WindowImpl.openInGameScreen(com.armsx2.ui.InGameScreen.Achievements)

    /** Open the full trophy list over the paused game, scoped to the running title. */
    fun openTrophies() = com.armsx2.ui.WindowImpl.openInGameScreen(com.armsx2.ui.InGameScreen.Trophies)

    fun updateSettings(transform: (Settings) -> Settings) {
        // ★ Transform the LIVE shared settings, not this screen's snapshot. state.value.settings is
        // only refreshed in load(), so every write here shipped the whole Settings object as it
        // looked when the menu opened — silently reverting anything changed elsewhere since. That
        // is the long-standing whole-object clobber, and it is why the FPS cap read back as 0
        // moments after being set: a later save from a stale snapshot re-pushed the old value.
        val updated = transform(InGameOverlay.settingsState.value)
        InGameOverlay.saveSettings(updated)
        state.value = state.value.copy(settings = updated)
    }

    private fun actionCount(tab: EmulationMenuTab): Int = when (tab) {
        // Whatever SessionPane drew; see sessionActions. Fast-forward used to sit at index 1 in the
        // grid with no entry in a separate dispatch table, so every index from 1 up ran its
        // neighbour: a pad press on Fast Forward restarted the game, and Close could not be
        // activated at all. There is one list now, so they cannot disagree.
        EmulationMenuTab.Session -> sessionActions.size
        EmulationMenuTab.Graphics -> 2
        EmulationMenuTab.Fixes -> 0
        EmulationMenuTab.Performance -> 3
        EmulationMenuTab.Controls -> 2
        EmulationMenuTab.Options -> 5
        EmulationMenuTab.Achievements -> 2
        // Just the "view trophies" gateway. The rows below it are read-only, and the
        // show-hidden toggle lives on the full screen the gateway opens.
        EmulationMenuTab.Trophies -> 1
    }

    private fun Int.floorMod(modulus: Int): Int = ((this % modulus) + modulus) % modulus
}

object EmulationMenuInputController {
    private var owner: EmulationMenuViewModel? = null
    private var pendingTab: EmulationMenuTab? = null

    // Two-zone nav. The pause menu is a vertical TAB column on the left and a
    // CONTENT pane on the right. `inContent` = false means the D-pad walks the tab
    // column (Up/Down between tabs, which switches the shown pane); Right (or A)
    // steps into the content pane, where every control is a SettingsControllerNav
    // registry item and the router drives it (Up/Down move, Left/Right adjust, A
    // confirm). B (or Left off the first control) returns to the tab column.
    val inContent = androidx.compose.runtime.mutableStateOf(false)
    private val nav get() = com.armsx2.ui.settings.SettingsControllerNav

    // Set by a modal panel drawn OVER the menu (Friends) for as long as it is open; the lambda
    // closes it.
    //
    // Without this the pad kept driving the menu underneath: move() falls through to the tab
    // column whenever inContent is false, so the D-pad walked tabs behind the panel and the
    // panel's own buttons — which are in the same registry — could never be reached. The overlay
    // is on top visually, so it has to be on top for input too.
    var overlayDismiss: (() -> Unit)? = null

    // Set with overlayDismiss by a panel that scrolls (the toy portals): Up or Down with no control
    // left that way scrolls it to that end instead, so the lines under the last control can be read
    var overlayEdgeScroll: ((Int) -> Unit)? = null

    fun bind(viewModel: EmulationMenuViewModel) {
        owner = viewModel
        // Where the menu was left (MenuPlace), unless it was opened for a tab
        val place = com.armsx2.ui.MenuPlace.takeIf { pendingTab == null }
        viewModel.load(pendingTab ?: place?.tab)
        pendingTab = null
        inContent.value = false
        // Left by the pad inside a pane: back in it, on the control it had. The pane composes a frame after
        // this, so the control is picked as it registers (unless the pad has moved by then).
        val id = place?.controlId
        // Only while the pad is in use: after a touch the tab reopens at its own scroll, and selecting
        // the control would scroll the page back to it.
        if (place != null && place.inContent && id != null && place.tab == viewModel.state.value.tab &&
            com.armsx2.ui.common.PadInput.active.value
        ) {
            inContent.value = true
            nav.clearSelection()
            if (!nav.selectById(id)) nav.focusWhenRegistered(null, id)
        }
    }

    fun unbind(viewModel: EmulationMenuViewModel) {
        if (owner === viewModel) owner = null
    }

    /** Opens the menu on [tab]; with none (the pad's menu button), where it was left (MenuPlace). An open menu
     *  just switches to [tab]. */
    /** XMB mode's in-game menu is the XMB (XmbInGame), which then takes every press. */
    private val xmb get() = com.armsx2.ui.xmb.XmbInGame

    fun open(tab: EmulationMenuTab? = null) {
        // Triangle while the XMB is up: the focused item's options, as on the console.
        if (tab != null && xmb.takesPad()) {
            xmb.options()
            return
        }
        val bound = owner
        // A bound menu takes the tab now; kept for bind() it would be applied again on the next opening
        if (bound != null) tab?.let { bound.selectTab(it) } else pendingTab = tab
        if (!com.armsx2.ui.WindowImpl.overlayVisible.value) InGameOverlay.open()
        inContent.value = false
    }

    private fun enterContent() {
        inContent.value = true
        nav.clearSelection()
        nav.move(1) // select the first content control so the highlight appears
        notePlace()
    }

    private fun exitContent() {
        inContent.value = false
        nav.clearSelection()
        notePlace()
    }

    /** The pad's place in the menu, for MenuPlace: its tab, and in the pane the control it has. */
    private fun notePlace() {
        val viewModel = owner ?: return
        if (overlayDismiss != null) return
        com.armsx2.ui.MenuPlace.note(viewModel.state.value.tab, inContent.value, nav.currentSelectedId())
    }

    fun move(dx: Int, dy: Int): Boolean {
        if (xmb.takesPad()) {
            xmb.move(dx, dy)
            return true
        }
        // A row picked up in the first tab's arrange view: up and down carry it.
        if (overlayDismiss == null && SessionOrder.lifted != null) {
            if (dy != 0) SessionOrder.step(if (dy < 0) -1 else 1)
            return true
        }
        // A panel is over the menu: everything is registry nav, there is no tab column to walk.
        if (overlayDismiss != null) {
            when {
                dy != 0 -> if (!nav.moveSpatial(0, dy)) overlayEdgeScroll?.invoke(dy)
                dx != 0 -> if (!nav.adjust(dx)) nav.moveSpatial(dx, 0)
            }
            return true
        }
        val viewModel = owner ?: return false
        if (!inContent.value) {
            // Tab column (vertical): Up/Down switch tabs; Right steps into content.
            when {
                dy < 0 -> viewModel.cycleTab(-1)
                dy > 0 -> viewModel.cycleTab(1)
                dx > 0 -> enterContent()
            }
            return true
        }
        // Content pane: registry-driven.
        when {
            dy != 0 -> nav.moveSpatial(0, dy)
            dx < 0 -> if (!nav.adjust(-1) && !nav.moveSpatial(-1, 0)) exitContent()
            dx > 0 -> if (!nav.adjust(1)) nav.moveSpatial(1, 0)
        }
        notePlace()
        return true
    }

    /** L1 / R1 always cycle tabs, snapping back to the tab column. */
    fun tab(delta: Int): Boolean {
        if (xmb.takesPad()) {
            xmb.page(delta)
            return true
        }
        // Swallowed while a panel is up: the tabs are behind it, and silently switching the pane
        // you cannot see is worse than doing nothing.
        if (overlayDismiss != null) return true
        val viewModel = owner ?: return false
        SessionOrder.finishArranging()
        if (inContent.value) exitContent()
        viewModel.cycleTab(delta)
        return true
    }

    fun confirm(): Boolean {
        if (xmb.takesPad()) {
            xmb.confirm()
            return true
        }
        if (overlayDismiss != null) { nav.confirm(); return true }
        owner ?: return false
        if (!inContent.value) { enterContent(); return true }
        nav.confirm()
        notePlace()
        return true
    }

    fun back(): Boolean {
        if (xmb.takesPad()) {
            xmb.back()
            return true
        }
        // Back closes the panel, not the menu behind it.
        overlayDismiss?.let { dismiss -> dismiss(); return true }
        // In the arrange view, B puts a picked-up row back, and otherwise leaves the view.
        if (SessionOrder.arranging) {
            if (SessionOrder.lifted != null) SessionOrder.putBack() else SessionOrder.finishArranging()
            return true
        }
        if (inContent.value) { exitContent(); return true }
        owner?.resume() ?: return false
        return true
    }
}
