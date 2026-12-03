package com.armsx2.navigation

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.EaseIn
import androidx.compose.animation.core.EaseOut
import androidx.compose.animation.core.MutableTransitionState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.ui.res.painterResource
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import android.content.res.Configuration
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.armsx2.runtime.MainActivityRuntime
import com.armsx2.i18n.I18n
import com.armsx2.i18n.str
import com.armsx2.ui.common.ArmsLogo
import com.armsx2.ui.common.StatusChip
import com.armsx2.ui.settings.controllerFocusable

// Warm gold for the RetroAchievements trophy, matching the old (refresh) UI's
// gold trophy rather than the flat monochrome nav glyphs.
private val TrophyGold = Color(0xFFFFC93C)

// Exit is the only row here that ends your session, so it gets the standard power-red rather
// than the neutral row tint — the same reason the trophy keeps its gold.
private val ExitRed = Color(0xFFE60012)

// Community/project links for the drawer's About section. Plain https on purpose: Android App
// Links hand these to the Discord/GitHub apps when they're installed and fall back to the
// browser when they aren't, so there's no app-specific scheme to special-case.
internal const val DiscordUrl = "https://discord.gg/2Tynvwhc4A"
internal const val GithubUrl = "https://github.com/ARMSX2/ARMSX3"
internal const val WebsiteUrl = "https://armsx2.net/armsx3"

/**
 * Opens an external link, telling the user when nothing on the device can handle it.
 *
 * Deliberately NOT Compose's LocalUriHandler.openUri(): AndroidUriHandler catches
 * ActivityNotFoundException internally and rethrows it as IllegalArgumentException, so a
 * try/catch on the documented type catches nothing and a browser-less device takes an
 * uncaught crash instead of a Toast (the existing AboutScreen links have that hole).
 *
 * Equally deliberate: no resolveActivity()/queryIntentActivities() pre-check. Those ARE subject
 * to Android 11+ package-visibility filtering (we declare no <queries>), so a "can anything
 * handle this?" guard can read null for a link that would in fact open — turning a working row
 * into a silent no-op. startActivity() is NOT filtered, so launch it and catch the real miss.
 */
internal fun openExternalUrl(context: Context, url: String) {
    try {
        context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
    } catch (_: ActivityNotFoundException) {
        // Built outside composition, so I18n.get rather than str().
        Toast.makeText(context, I18n.get("about.openFailed"), Toast.LENGTH_LONG).show()
    }
}

private data class DrawerItem(
    val titleKey: String,
    val glyph: String,
    // A nav destination OR an action (onAction). Action rows (e.g. Boot BIOS) run onAction and
    // close the drawer instead of navigating to a screen.
    val destination: AppRoute? = null,
    val iconRes: Int? = null,
    // Null = tint the icon like the row's text. Only the trophy pins a fixed colour.
    val iconTint: Color? = null,
    val onAction: (() -> Unit)? = null,
    // Overlay the live "friends online" count on this row's glyph. Only Friends uses it — the
    // point is to be visible from the drawer without opening the screen.
    val friendsBadge: Boolean = false,
    // RPCN shows the firmware's own avatar for this user in place of its glyph, once it is read
    val rpcnAvatar: Boolean = false,
    // XMB Mode shows the ARMSX3 logo's wave in place of a glyph
    val xmbWave: Boolean = false,
)

@Composable
fun NavigationDrawer(
    visible: Boolean,
    selected: AppRoute,
    onDismiss: () -> Unit,
    onNavigate: (AppRoute) -> Unit,
) {
    BackHandler(enabled = visible, onBack = onDismiss)
    val scrimState = remember { MutableTransitionState(false) }
    val panelState = remember { MutableTransitionState(false) }
    val appContext = LocalContext.current.applicationContext
    LaunchedEffect(visible) {
        scrimState.targetState = visible
        panelState.targetState = visible
        // XMB Mode's row plays the console's chime the moment it is picked, so the XMB's sounds
        // are read from the firmware (and the theme) while the drawer opens, once per run
        if (visible && !com.armsx2.ui.xmb.XmbSounds.loaded()) {
            val theme = com.armsx2.ui.xmb.XmbTheme.entry()
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                if (com.armsx2.ui.xmb.XmbFirmware.devFlash() != null) com.armsx2.ui.xmb.XmbTheme.apply(appContext, theme)
            }
        }
    }
    Box(Modifier.fillMaxSize()) {
        AnimatedVisibility(
            visibleState = scrimState,
            enter = fadeIn(tween(210, easing = EaseOut)),
            exit = fadeOut(tween(250, easing = EaseIn)),
        ) {
            Box(
                Modifier
                    .fillMaxSize()
                    .background(Color.Black.copy(alpha = 0.54f))
                    .clickable(onClick = onDismiss),
            )
        }
        AnimatedVisibility(
            visibleState = panelState,
            enter = slideInHorizontally(tween(320, easing = EaseOut)) { -it },
            exit = slideOutHorizontally(tween(220, easing = EaseIn)) { -it },
            modifier = Modifier.align(Alignment.CenterStart),
        ) {
            Surface(
                modifier = Modifier
                    .fillMaxHeight()
                    .widthIn(min = 286.dp, max = 340.dp)
                    .fillMaxWidth(0.42f),
                shape = RoundedCornerShape(topEnd = 30.dp, bottomEnd = 30.dp),
                color = MaterialTheme.colorScheme.surface,
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.55f)),
                shadowElevation = 18.dp,
            ) {
                DrawerContent(selected, onNavigate, onDismiss)
            }
        }
    }
}

@Composable
private fun DrawerContent(selected: AppRoute, onNavigate: (AppRoute) -> Unit, onDismiss: () -> Unit) {
    val isLandscape = LocalConfiguration.current.orientation == Configuration.ORIENTATION_LANDSCAPE
    val context = LocalContext.current
    // Exit moved here from the library overflow menu; it keeps its confirmation, which is the whole
    // point of the row — quitting mid-session without one loses whatever is not saved.
    val exitConfirm = androidx.compose.runtime.remember { androidx.compose.runtime.mutableStateOf(false) }
    if (exitConfirm.value) {
        androidx.compose.material3.AlertDialog(
            onDismissRequest = { exitConfirm.value = false },
            title = { androidx.compose.material3.Text(str("games.exit.title")) },
            text = { androidx.compose.material3.Text(str("games.exit.message")) },
            confirmButton = {
                androidx.compose.material3.TextButton(onClick = {
                    exitConfirm.value = false
                    MainActivityRuntime.exitApp()
                }) { androidx.compose.material3.Text(str("games.toolbar.exit")) }
            },
            dismissButton = {
                androidx.compose.material3.TextButton(onClick = { exitConfirm.value = false }) {
                    androidx.compose.material3.Text(str("action.cancel"))
                }
            },
        )
    }
    // Intuitive glyphs that read as what they do — matching the in-game overlay's emoji-icon style
    // (the old box-drawing characters like ▦ ◉ ⌁ ✦ were unclear per tester feedback).
    val primary = listOf(
        DrawerItem("games.section.library", "🎮", AppRoute.Home),
        // Boot any file without adding it to the library: an ISO, a playlist, an EBOOT, or a .pkg,
        // which installs first. Ported from ARMSX2's drawer.
        DrawerItem("action.launchGame", "📂", onAction = { MainActivityRuntime.promptLaunchGame(); onDismiss() }),
        // Boot straight into the PS2 system BIOS with no disc — distinct from "BIOS Location"
        // below, which only points the emulator at your BIOS file.
        DrawerItem("bios.boot.title", "▶️", onAction = { MainActivityRuntime.startBios(); onDismiss() }),
        // The app itself laid out as the console's XMB, coming up with its boot animation.
        DrawerItem("xmb.mode", "", onAction = { com.armsx2.ui.xmb.XmbMode.enter(); onDismiss() }, xmbWave = true),
        // ARMSX3: RetroAchievements removed - RA has no PS3 support at all, so
        // the screen could only ever be empty. PS3 TROPHIES take its slot: RPCS3
        // tracks the real ones the games unlock, and its own list is reachable only
        // from inside a running game (the home menu's Trophies item, which shows
        // that game's set alone). This is the across-titles browser, which was
        // Qt-only upstream and so had no Android entry point at all.
        DrawerItem("trophies.title", "🏆", AppRoute.Trophies),
        DrawerItem("action.appSettings", "⚙️", AppRoute.Settings()),
        // Everything the core exposes, generated from its config tree rather than
        // hand-written. The curated tabs above stay small on purpose; this is the
        // escape hatch for the rest of the PS3 config.
        DrawerItem("core.settings.title", "🧩", AppRoute.CoreSettings),
    )
    val managers = listOf(
        // Moved off the library overflow menu, which was its only entry point. Sits first, beside
        // BIOS Location: both answer "where are my files".
        DrawerItem("games.overflow.setup", "📂",
            onAction = { MainActivityRuntime.reopenSetup(); onDismiss() }),
        DrawerItem("setup.step.bios.title", "📀", AppRoute.BiosManager),
        // Install .pkg games/updates/DLC. The native installer was always there; this
        // is the entry point it never had.
        DrawerItem("packages.title", "📦", AppRoute.PackageInstaller),
        // Online play: the RPCN account, its friends and servers. In Settings it only appears
        // once PSN status is RPCN, which was no help to someone looking for where to sign in.
        DrawerItem("rpcn.screen.title", "\uD83D\uDEF0\uFE0F", AppRoute.Rpcn, rpcnAvatar = true),
        // ARMSX3: PS2 memory cards removed - PS3 uses HDD save data instead.
        DrawerItem("savestate.title.loadManage", "📥", AppRoute.SaveManager()),
        DrawerItem("tab.controls", "🕹️", AppRoute.ControllerManager),
        // Patches: RPCS3's own hash-addressed patch.yml, not PNACH. Goes to the
        // global list; per-game patches are reached from the game's own settings,
        // where the serial filters the list.
        DrawerItem("tab.patches", "\u2728", AppRoute.Settings(SettingsCategory.Patches)),
        // Mods: the library filtered to titles that can take them. Unlike Patches there is no
        // global mod list to show, so this is a front door rather than a second view of the
        // same data. The per-game tab is the last chip in a scrolling strip behind a long
        // press, which is no way to find out a feature exists.
        DrawerItem("mods.library.title", "\uD83D\uDEE0\uFE0F", AppRoute.ModLibrary),
        // Its own row under Mods, not a tab inside it: both change how a game runs, but clock caps
        // are for every game at once and have nothing to do with the moddable-titles list.
        DrawerItem("underclock.title", "\uD83C\uDF21\uFE0F", AppRoute.Underclocking),
        // ARMSX3: texture packs removed. PCSX2 replaces GS textures by hash;
        // RPCS3 has no texture-replacement system, so the screen managed nothing.
        // RetroArch shader chains cover this ground and live in Renderer settings.
    )
    // Link-out rows: they reuse the existing onAction path (like Boot BIOS) rather than a
    // destination, so they leave the drawer via startActivity and close it behind them.
    val about = listOf(
        DrawerItem("about.discord", "💬", iconRes = com.armsx2.R.drawable.ic_discord,
            onAction = { openExternalUrl(context, DiscordUrl); onDismiss() }),
        DrawerItem("about.github", "🐙", iconRes = com.armsx2.R.drawable.ic_github,
            onAction = { openExternalUrl(context, GithubUrl); onDismiss() }),
        DrawerItem("about.website", "🌐", onAction = { openExternalUrl(context, WebsiteUrl); onDismiss() }),
        // In-app release notes. A destination rather than a link-out because the point is to read
        // what changed without leaving for a browser — the GitHub row above is still there for
        // anyone who wants the repo itself.
        DrawerItem("news.title", "📰", AppRoute.News),
        DrawerItem("friends.title", "👥", AppRoute.Friends, friendsBadge = true),
        DrawerItem("remoteplay.title", "📡", AppRoute.RemotePlay),
        // About left the settings tab strip: it is a read-only page, not a setting, and it sat in
        // the tab row costing a slot on every settings visit.
        DrawerItem("about.title", "ℹ️", AppRoute.About),
    )
    // Exit gets its own trailing section. It was briefly filed under ABOUT, next to the Discord and
    // GitHub links, where nobody would think to look for "quit".
    val session = listOf(
        DrawerItem("games.toolbar.exit", "⏻", iconRes = com.armsx2.R.drawable.ic_power,
            iconTint = ExitRed, onAction = { exitConfirm.value = true }),
    )

    Column(
        Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .windowInsetsPadding(
                WindowInsets.safeDrawing.only(
                    if (isLandscape) WindowInsetsSides.Bottom else WindowInsetsSides.Vertical,
                ),
            )
            .padding(horizontal = 8.dp, vertical = 16.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            ArmsLogo(Modifier.weight(1f))
            StatusChip(if (MainActivityRuntime.nativeReady.value) str("backend.driver.active") else str("memcard.status.coreStarting"))
        }
        Spacer(Modifier.height(20.dp))
        DrawerSection(str("games.section.library"), primary, selected, onNavigate, focusFirst = true)
        Spacer(Modifier.height(14.dp))
        HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.45f))
        Spacer(Modifier.height(14.dp))
        DrawerSection(str("ra.options.header"), managers, selected, onNavigate)
        Spacer(Modifier.height(14.dp))
        HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.45f))
        Spacer(Modifier.height(14.dp))
        DrawerSection(str("about.section.header"), about, selected, onNavigate)
        Spacer(Modifier.height(14.dp))
        HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.45f))
        Spacer(Modifier.height(14.dp))
        DrawerSection(str("games.section.app"), session, selected, onNavigate)
    }
}

@Composable
private fun DrawerSection(
    title: String,
    items: List<DrawerItem>,
    selected: AppRoute,
    onNavigate: (AppRoute) -> Unit,
    focusFirst: Boolean = false,
) {
    Text(
        title.uppercase(),
        style = MaterialTheme.typography.labelMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        letterSpacing = 1.2.sp,
        modifier = Modifier.padding(horizontal = 8.dp, vertical = 6.dp),
    )
    items.forEachIndexed { index, item ->
        DrawerRow(
            // Keyed by titleKey, NOT by the destination class: SettingsControllerNav keys both
            // register() and setPosition() by this id, so two rows sharing one id collapse into a
            // single entry at whichever row composed last -- and the other becomes unreachable by
            // controller while still clickable by touch. Settings and Patches are both
            // AppRoute.Settings, which is exactly how the Settings row went missing from pad nav
            // (it jumped Trophies -> All Core Settings). titleKeys are unique per row.
            controllerId = "drawer.${item.titleKey}",
            title = str(item.titleKey),
            glyph = item.glyph,
            iconRes = item.iconRes,
            iconTint = item.iconTint,
            friendsBadge = item.friendsBadge,
            rpcnAvatar = item.rpcnAvatar,
            xmbWave = item.xmbWave,
            selected = item.destination != null && sameDestination(selected, item.destination),
            onClick = { item.onAction?.invoke() ?: item.destination?.let(onNavigate) },
        )
    }
}

@Composable
private fun DrawerRow(
    controllerId: String,
    title: String,
    glyph: String,
    iconRes: Int? = null,
    // Null tints the icon like the row's text. Only the trophy wants a fixed brand colour;
    // the About rows' marks must follow the row so they don't render gold.
    iconTint: Color? = null,
    friendsBadge: Boolean = false,
    rpcnAvatar: Boolean = false,
    xmbWave: Boolean = false,
    selected: Boolean,
    onClick: () -> Unit,
) {
    val contentColor = when {
        selected -> MaterialTheme.colorScheme.onPrimaryContainer
        else -> MaterialTheme.colorScheme.onSurface
    }
    Surface(
        onClick = onClick,
        modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp)
            .controllerFocusable(controllerId, RoundedCornerShape(18.dp), onConfirm = onClick),
        shape = RoundedCornerShape(18.dp),
        color = if (selected) MaterialTheme.colorScheme.primaryContainer else Color.Transparent,
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            if (iconRes != null) {
                Box(Modifier.width(32.dp), contentAlignment = Alignment.Center) {
                    Icon(painterResource(iconRes), contentDescription = null, tint = iconTint ?: contentColor, modifier = Modifier.size(24.dp))
                }
            } else if (xmbWave) {
                Box(Modifier.width(32.dp), contentAlignment = Alignment.CenterStart) {
                    com.armsx2.ui.xmb.XmbWaveIcon(Modifier.size(26.dp))
                }
            } else if (rpcnAvatar) {
                // The glyph until the picture is read, and for good without the firmware
                val avatar = com.armsx2.ui.settings.rememberDefaultAvatar()
                Box(Modifier.width(32.dp), contentAlignment = Alignment.CenterStart) {
                    if (avatar != null) {
                        androidx.compose.foundation.Image(avatar, contentDescription = null, modifier = Modifier.size(28.dp))
                    } else {
                        Text(glyph, color = contentColor, fontSize = 22.sp, fontWeight = FontWeight.Bold)
                    }
                }
            } else if (friendsBadge) {
                Box(Modifier.width(32.dp)) {
                    Text(glyph, color = contentColor, fontSize = 22.sp, fontWeight = FontWeight.Bold)
                    com.armsx2.ui.friends.FriendsCountBadge(
                        Modifier.align(Alignment.TopEnd).offset(x = 4.dp, y = (-6).dp),
                    )
                }
            } else {
                Text(glyph, color = contentColor, fontSize = 22.sp, fontWeight = FontWeight.Bold, modifier = Modifier.width(32.dp))
            }
            Text(title, color = contentColor, style = MaterialTheme.typography.titleMedium)
        }
    }
}

private fun sameDestination(current: AppRoute, target: AppRoute): Boolean = when (target) {
    AppRoute.Home -> current is AppRoute.Home
    is AppRoute.Settings -> current is AppRoute.Settings
    is AppRoute.BiosManager -> current is AppRoute.BiosManager
    AppRoute.PackageInstaller -> current is AppRoute.PackageInstaller
    AppRoute.CoreSettings -> current is AppRoute.CoreSettings
    is AppRoute.SaveManager -> current is AppRoute.SaveManager
    AppRoute.ModLibrary -> current is AppRoute.ModLibrary
    AppRoute.Underclocking -> current is AppRoute.Underclocking
    AppRoute.ControllerManager -> current is AppRoute.ControllerManager
    AppRoute.TextureManager -> current is AppRoute.TextureManager
    AppRoute.Achievements -> current is AppRoute.Achievements
    AppRoute.Trophies -> current is AppRoute.Trophies
    AppRoute.Language -> current is AppRoute.Language
    AppRoute.News -> current is AppRoute.News
    AppRoute.Friends -> current is AppRoute.Friends
    AppRoute.Rpcn -> current is AppRoute.Rpcn
    AppRoute.RemotePlay -> current is AppRoute.RemotePlay
    // The licenses screen is a page of About, so the drawer keeps About lit there.
    AppRoute.About -> current is AppRoute.About || current is AppRoute.Licenses
    AppRoute.Licenses -> current is AppRoute.Licenses
}
