package com.armsx2.ui

import com.armsx2.input.KeyboardExtraKeys
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import com.armsx2.EmuState
import com.armsx2.runtime.MainActivityRuntime
import kotlinx.coroutines.flow.first

/** A full manager screen shown as an overlay over the paused game (in-game menu). */
enum class InGameScreen {
    Settings, CoreSettings, Achievements, Controls, Skins, Textures, SaveState, LoadState,
    // PS3 trophies for the RUNNING title (the library's Trophies screen, scoped).
    Trophies,
    // All Settings' Hotkeys page, from the quick menu's Controller tab.
    Hotkeys,
}

object WindowImpl {
    val toolbarVisible = mutableStateOf(true)
    val showLibrary = mutableStateOf(false)
    val overlayVisible = mutableStateOf(false)
    // Full manager screen shown over the (paused) game — null when none is open.
    // Replaces the earlier per-screen booleans; the in-game menu routes here so the
    // library's Settings / Controls / Skins
    // screens are all reachable in-game, each resuming the game on dismiss.
    val inGameScreen = mutableStateOf<InGameScreen?>(null)

    /** True whenever a Compose frontend surface is drawn on top of a running
     *  game (pause menu, an in-game manager/settings/Save-Load screen, the memory
     *  card dialog, or the library). While any of these is up the embedded game
     *  SurfaceView must release Android focus so Compose can receive the
     *  controller D-pad/A/B (see the focus-release effect in MainActivityRuntime).
     *  Read from composable/effect scopes so recomposition tracks the states. */
    val frontendCovers: Boolean
        get() = overlayVisible.value ||
            inGameScreen.value != null ||
            showLibrary.value ||
            com.armsx2.ui.MemoryCardManager.visible.value ||
            // The shader editor can be opened from the pause menu, which CLOSES as it
            // opens — without this the game would take focus back mid-edit and eat the
            // D-pad the editor runs on.
            com.armsx2.ui.common.ShaderParamsEditor.visible ||
            com.armsx2.ui.common.GlobalConfirm.overGame

    fun openInGameScreen(screen: InGameScreen) {
        overlayVisible.value = false
        inGameScreen.value = screen
    }

    fun dismissInGameScreen() {
        inGameScreen.value = null
        resumeIfPaused()
    }

    private fun resumeIfPaused() {
        // Deliberately NOT gated on eState == PAUSED any more. eState is driven by
        // Host::OnVMPaused/OnVMResumed, which fire at the very END of VMManager::SetState — after
        // the pause edge has already parked MTVU/MTGS — so it lags the real VM state. A stale
        // RUNNING here silently skipped the resume and left the game frozen with no overlay up,
        // which is the mirror of the bug in the focus-effect backstop. The native resume() is
        // already a no-op unless the VM is exactly Paused, so calling it unconditionally is safe
        // and drops the stale-state dependency entirely.
        if (!com.armsx2.ui.touch.TouchControls.editMode.value) {
            MainActivityRuntime.resume()
        }
    }

    @Composable
    fun Window(content: @Composable () -> Unit) {
        // Interface scaling (On-Screen tab: UI Size / UI Font Size). Applied HERE because
        // this is the one place every frontend surface passes through — the library, the
        // pause menu, the in-game manager screens and the shader editor are all inside
        // this Box. ScaledUi existed but had no call site at all, so both sliders wrote a
        // pref that nothing ever read: they moved, they persisted, and nothing resized.
        val baseDensity = LocalDensity.current
        ScaledUi {
            Box(Modifier.fillMaxSize().background(Color.Black)) {
                content()

                // RetroArch overlay artwork (bezel / border), drawn OVER the game frame but UNDER
                // the touch controls — so it can frame the picture without ever covering a button.
                // Free to composite (it's one image), which is the point: it stacks with a shader
                // preset instead of competing with one.
                //
                // Gated on a game actually being on screen. Window() is the ONE surface every
                // frontend passes through — the game library included — so an ungated draw here
                // painted the bezel over the library itself. Same RUNNING || PAUSED test the touch
                // controls use, and suppressed while the library is pulled up over a running game,
                // which is the other surface this Box hosts.
                val gameOnScreen = MainActivityRuntime.eState.value == EmuState.RUNNING ||
                    MainActivityRuntime.eState.value == EmuState.PAUSED
                // Which overlay is the running game's setting (global, or the game's own): read
                // again when the game, its settings, or the menus over it change.
                val runningGame = MainActivityRuntime.currentGame.value
                val gameSettings = com.armsx2.ui.InGameOverlay.settingsState.value
                androidx.compose.runtime.LaunchedEffect(gameOnScreen, runningGame, gameSettings, overlayVisible.value, showLibrary.value) {
                    if (gameOnScreen) com.armsx2.OverlayRepo.refresh()
                }
                if (gameOnScreen && !showLibrary.value) {
                    com.armsx2.OverlayRepo.activeBitmap()?.let { art ->
                        androidx.compose.foundation.Image(
                            bitmap = art.asImageBitmap(),
                            contentDescription = null,
                            modifier = Modifier.fillMaxSize(),
                            contentScale = androidx.compose.ui.layout.ContentScale.FillBounds,
                            alpha = com.armsx2.OverlayRepo.opacity.floatValue,
                        )
                    }
                }

                // The touch controls keep the REAL density. Their size and position come
                // from the user's own touch layout, so rescaling them would drag the
                // buttons out from under the player's thumbs — which is why the setting
                // says it doesn't touch them. The game surface needs no such guard: it is
                // fillMaxSize, so density can't move it.
                CompositionLocalProvider(
                    LocalDensity provides baseDensity,
                    LocalLayoutDirection provides LayoutDirection.Ltr,
                ) {
                    com.armsx2.ui.touch.TouchControlsOverlay()
                }

                // The keys the IME does not have (arrows, Esc, Tab, function row), shown only
                // while the emulated keyboard is up. Outside the density override above: this
                // is normal UI and should scale with the UI scale setting, unlike the touch
                // controls, whose size comes from the user's own layout.
                KeyboardExtraKeys()

            if (showLibrary.value && MainActivityRuntime.eState.value == EmuState.RUNNING && !overlayVisible.value) {
                Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.scrim.copy(alpha = 0.56f))) {
                    com.armsx2.navigation.AppNavigation()
                    Box(
                        modifier = Modifier
                            .align(Alignment.TopEnd)
                            .padding(16.dp)
                            .size(40.dp)
                            .clip(CircleShape)
                            .background(MaterialTheme.colorScheme.surfaceVariant)
                            .clickable { showLibrary.value = false },
                        contentAlignment = Alignment.Center,
                    ) {
                        Text("✕", color = MaterialTheme.colorScheme.onSurface, fontWeight = FontWeight.Bold)
                    }
                }
            }

            if (overlayVisible.value) {
                // XMB mode: the XMB, as the console shows it over a game; Quick Menu there opens this
                // pause menu instead until it next closes.
                if (com.armsx2.ui.xmb.XmbMode.active.value && !com.armsx2.ui.xmb.XmbInGame.classic.value) {
                    // The console's own layout, left to right in any language (as on the XMB home).
                    androidx.compose.runtime.CompositionLocalProvider(
                        androidx.compose.ui.platform.LocalLayoutDirection provides androidx.compose.ui.unit.LayoutDirection.Ltr,
                    ) {
                        com.armsx2.ui.xmb.XmbInGameMenu()
                    }
                } else {
                    com.armsx2.ui.emulation.EmulationMenuScreen()
                }
            }

            // Full manager screen over the paused game; dismiss (back or the screen's
            // own back arrow) resumes it. Same overlay pattern as All Settings.
            inGameScreen.value?.let { screen ->
                androidx.activity.compose.BackHandler(enabled = true) { dismissInGameScreen() }
                Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) {
                    val dismiss = { dismissInGameScreen() }
                    when (screen) {
                        InGameScreen.Settings -> com.armsx2.ui.settingshub.SettingsScreen(
                            initialCategory = com.armsx2.navigation.SettingsCategory.General,
                            game = MainActivityRuntime.currentGame.value,
                            onBack = dismiss,
                        )
                        // Every core node, over the paused game. Scope and serial come from the
                        // overlay's own scope state, which InGameOverlay.open() resolves for the
                        // running title, so an edit made mid-session is remembered for that title
                        // instead of following the next game that boots. The drawer route stays
                        // global (see AppNavigation).
                        InGameScreen.CoreSettings -> com.armsx2.ui.settings.CoreSettingsScreen(
                            onBack = dismiss,
                            scope = InGameOverlay.settingsScope.value,
                            serial = InGameOverlay.currentSerial.value,
                        )
                        InGameScreen.Achievements -> com.armsx2.ui.achievements.AchievementsScreen(onBack = dismiss)
                        InGameScreen.Controls -> com.armsx2.ui.controls.ControllerManagerScreen(onBack = dismiss)
                        // Straight to the Skins tab of the real settings hub rather than a
                        // bespoke screen: it already has the scope plumbing, so opening it
                        // WITH the running game is what surfaces the per-game skin toggle.
                        InGameScreen.Skins -> com.armsx2.ui.settingshub.SettingsScreen(
                            initialCategory = com.armsx2.navigation.SettingsCategory.Skins,
                            game = MainActivityRuntime.currentGame.value,
                            onBack = dismiss,
                        )
                        // Same for Hotkeys, from the quick menu's Controller tab: binding one is
                        // something you find you need mid-game, like the Pressure Modifier toggle.
                        InGameScreen.Hotkeys -> com.armsx2.ui.settingshub.SettingsScreen(
                            initialCategory = com.armsx2.navigation.SettingsCategory.Hotkeys,
                            game = MainActivityRuntime.currentGame.value,
                            onBack = dismiss,
                        )
                        // Texture packs were only reachable via All Settings -> Renderer,
                        // which is the worst place for them: the pack folder must match the
                        // RUNNING game's serial, so the screen is only meaningful with a game
                        // loaded. Open it directly over the paused game like the other managers.
                        InGameScreen.Textures -> com.armsx2.ui.textures.TextureManagerScreen(onBack = dismiss)
                        InGameScreen.SaveState -> com.armsx2.ui.saves.SaveStatePickerScreen(
                            mode = com.armsx2.ui.saves.SaveMode.Save, onBack = dismiss,
                        )
                        InGameScreen.LoadState -> com.armsx2.ui.saves.SaveStatePickerScreen(
                            mode = com.armsx2.ui.saves.SaveMode.Load, onBack = dismiss,
                        )
                        // The library's Trophies screen, scoped to the running title. Same
                        // screen, not a second implementation. Keyed to the same ViewModel the
                        // pause menu's Trophies pane uses, so the set it already scanned is
                        // reused instead of being read off disk again.
                        InGameScreen.Trophies -> com.armsx2.ui.trophies.TrophiesScreen(
                            onBack = dismiss,
                            currentGameOnly = true,
                            viewModel = androidx.lifecycle.viewmodel.compose.viewModel(
                                key = com.armsx2.ui.emulation.InGameTrophiesVmKey,
                            ),
                        )
                    }
                }
            }

                // LAST = topmost. The shader-parameter editor is opened FROM the settings
                // tab and from the pause menu, so it has to draw over both; hosting it here
                // rather than inside ShaderChainSection is also what lets it be full-screen
                // instead of a block inside a scrolling pane.
                com.armsx2.ui.common.ShaderParamsEditorHost()

                // THE on-screen keyboard host — exactly one, here, above everything.
                //
                // It used to be hosted per-screen (library + shader editor). That breaks the
                // moment a caller isn't one of those: Settings is a NAVIGATION DESTINATION
                // (AppNavigation: AppRoute.Settings), a sibling of AppRoute.Home, so opening it
                // unmounts HomeScreen and takes its host with it. A keyboard opened from the
                // per-game Info tab therefore had nothing rendering it, and only appeared once
                // the user backed out to Home and remounted the host — which is exactly how the
                // bug read: "the keyboard shows when I exit the settings menu".
                //
                // Hosting it once at the top of the Box every surface passes through makes it
                // reachable from any screen, and placing it AFTER the shader editor keeps it
                // above the one other full-screen layer that opens it.
                com.armsx2.ui.home.LibraryKeyboard.Overlay(this)

                // Leaving XMB mode: the XMB powering down and ARMSX3's intro, over every screen,
                // since the XMB itself goes away behind it.
                androidx.compose.runtime.CompositionLocalProvider(
                    androidx.compose.ui.platform.LocalLayoutDirection provides androidx.compose.ui.unit.LayoutDirection.Ltr,
                ) {
                    com.armsx2.ui.xmb.XmbShutdownOverlay()
                }

                // Transient top-left "Welcome Back!" banner (and any future brief note) — hosted
                // here for the same reason as the keyboard: reachable above every surface. In XMB
                // mode, the console's notices in the top right instead, the friends', invites' and
                // compiling ones with it (XmbNotices).
                if (com.armsx2.ui.xmb.XmbMode.active.value) {
                    // In the console's places, left to right in any language, as the XMB itself.
                    androidx.compose.runtime.CompositionLocalProvider(
                        androidx.compose.ui.platform.LocalLayoutDirection provides androidx.compose.ui.unit.LayoutDirection.Ltr,
                    ) {
                        com.armsx2.ui.xmb.XmbNotices()
                    }
                } else {
                    com.armsx2.ui.WelcomeBannerOverlay(this)
                }

                // "Compiling PPU modules" while a game compiles code during play (CompileBanner.kt).
                com.armsx2.ui.CompileBannerOverlay(this)

                // Controller Preview, over the screen or menu that opened it.
                com.armsx2.ui.controls.ControllerPreview.Host()

                // App-wide confirmation prompts. Hosted last so the scrim covers everything,
                // and here rather than at the call site because a prompt raised from inside a
                // scrolling settings tab would clip to that tab and scroll away with it.
                com.armsx2.ui.common.GlobalConfirm.Host()

                // The driver offer after an app update (DriverUpdateOffer). Held back while a game
                // runs, so a game started mid-lookup is not covered by it; it shows on return. In
                // XMB Mode the XMB's own dialog makes it.
                if (MainActivityRuntime.eState.value == EmuState.STOPPED) {
                    com.armsx2.ui.common.DriverUpdateOverlay()
                    if (com.armsx2.ui.xmb.XmbMode.active.value) com.armsx2.ui.xmb.XmbDriverOffer()
                }

                // An install another app asked for (issue #188). Last, so it covers everything,
                // and here because the request can arrive while any screen is open.
                com.armsx2.ui.packages.ExternalInstallHost()
            }
        }
    }
}
