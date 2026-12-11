package com.armsx2.ui.emulation

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.armsx2.MenuSfx
import com.armsx2.i18n.str

/**
 * Why the game stopped, when one of its threads dies of a fatal error.
 *
 * The game then stops where it was, and on screen that is a freeze with nothing said: a tester whose
 * every game "got stuck at SPU compile" had a network thread killed for wanting RPCN, which only the
 * log showed. The reason RPCS3 gives is in English, so a line of our own says what to do about it,
 * for the causes there is something to do about.
 *
 * Polled with the RPCN invites while a game runs (MainActivityRuntime.onStart), and up until the
 * game is stopped or the banner is tapped away.
 */
object GameErrorNotice {
    /** The reason, its first line only, or null. [DRIVER_HINT] for the driver notice. */
    val reason = mutableStateOf<String?>(null)

    /**
     * Not an error: some of the game's graphics could not be built by Qualcomm's own driver, and
     * their draws are skipped while the game runs on (VKProgramPipeline.cpp, program::try_link).
     * Turnip builds them: LittleBigPlanet Karting stopped at its first loading screen on an
     * Adreno 735 with driver 512.762, before such pipelines were skipped.
     */
    const val DRIVER_HINT = "\u0000driver-hint"

    /**
     * Not RPCS3's reason but ours: a write failed because the storage is full (errno 28). RPCS3 says
     * only "Verification failed" on its first line; the errno is on the next, and the game then
     * freezes with nothing to tell the user why (Persona 5 on a full SD card, 12-11). The game's own
     * write (sys_fs_*: its saves, its install cache) and ARMSX3's (caches) get different words.
     */
    const val STORAGE_FULL_GAME = "\u0000storage-full-game"
    const val STORAGE_FULL_CACHE = "\u0000storage-full-cache"

    private fun storageFull(error: String): String? = when {
        "errno=28" !in error && "No space left on device" !in error -> null
        "sys_fs_" in error -> STORAGE_FULL_GAME
        else -> STORAGE_FULL_CACHE
    }

    /** With what the core gave (Rpcs3Bridge.takeGameError). On the main thread. */
    fun show(error: String) {
        val line = storageFull(error) ?: error.lineSequence().firstOrNull { it.isNotBlank() }?.trim() ?: return
        // XMB mode tells it in the console's dialog, which plays the console's error sound itself.
        if ((reason.value == null || reason.value == DRIVER_HINT) && !com.armsx2.ui.xmb.XmbMode.active.value) MenuSfx.play(MenuSfx.Event.POPUP_OPEN)
        reason.value = line
    }

    /** Once per app run (Rpcs3Bridge.takeDriverHint). Never over an error. On the main thread. */
    fun showDriverHint() {
        if (reason.value != null) return
        if (!com.armsx2.ui.xmb.XmbMode.active.value) MenuSfx.play(MenuSfx.Event.POPUP_OPEN)
        reason.value = DRIVER_HINT
    }

    /** The I18n key of the title for [reason]. */
    fun titleKey(reason: String?): String = when (reason) {
        DRIVER_HINT -> "game.driverHint.title"
        STORAGE_FULL_GAME, STORAGE_FULL_CACHE -> "game.error.storageFull.title"
        else -> "game.error.title"
    }

    /** The line under ours: RPCS3's reason, or nothing for the notices that are our own words. */
    fun detail(reason: String?): String? = reason?.takeIf { !it.startsWith('\u0000') }

    fun clear() {
        reason.value = null
    }

    /** The I18n key of our line for [reason]: what to do about it, where there is something to say. */
    fun explanationKey(reason: String?): String = when {
        reason == null -> "game.error.other"
        reason == DRIVER_HINT -> "game.driverHint.body"
        reason == STORAGE_FULL_GAME -> "game.error.storageFull.game"
        reason == STORAGE_FULL_CACHE -> "game.error.storageFull.cache"
        "RPCN" in reason -> "game.error.rpcn"
        // A GPU driver that caps how much vertex data one draw can read (VKVertexBuffers.cpp,
        // throw_vertex_view_limit). Old Mali drivers: a Mali-G76 on r26p0 stopped at the first screen.
        "GPU driver limit" in reason -> "game.error.gpuLimit"
        else -> "game.error.other"
    }
}

@Composable
fun GameErrorBanner() {
    val reason by GameErrorNotice.reason

    // XMB mode: the console's error dialog in the XMB instead, unless no XMB could take it.
    if (com.armsx2.ui.xmb.XmbMode.active.value && com.armsx2.ui.xmb.xmbGameError(reason)) return

    // The driver notice is not an error: it goes by itself after a while (an error stays until tapped)
    androidx.compose.runtime.LaunchedEffect(reason) {
        if (reason == GameErrorNotice.DRIVER_HINT) {
            kotlinx.coroutines.delay(12_000)
            if (GameErrorNotice.reason.value == GameErrorNotice.DRIVER_HINT) GameErrorNotice.clear()
        }
    }

    AnimatedVisibility(
        visible = reason != null,
        enter = fadeIn(tween(180)) + slideInVertically(tween(240)) { -it },
        exit = fadeOut(tween(160)) + slideOutVertically(tween(200)) { -it },
    ) {
        // Held separately so the exit animation still has something to draw after the state clears
        val shown = remember(reason) { reason }.orEmpty()
        val what = str(GameErrorNotice.explanationKey(shown))
        val hint = shown == GameErrorNotice.DRIVER_HINT

        Surface(
            modifier = Modifier
                .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Top))
                .padding(horizontal = 14.dp, vertical = 10.dp)
                .widthIn(max = 560.dp)
                .clickable { GameErrorNotice.clear() },
            shape = RoundedCornerShape(16.dp),
            color = MaterialTheme.colorScheme.surfaceVariant,
            border = BorderStroke(1.dp, (if (hint) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error).copy(alpha = 0.8f)),
            shadowElevation = 14.dp,
        ) {
            Column(Modifier.padding(horizontal = 16.dp, vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(
                    str(GameErrorNotice.titleKey(shown)),
                    style = MaterialTheme.typography.bodyLarge,
                    fontWeight = FontWeight.SemiBold,
                    color = if (hint) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error,
                )
                Text(what, style = MaterialTheme.typography.bodyMedium)
                GameErrorNotice.detail(shown)?.let {
                    Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
    }
}
