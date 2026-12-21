package com.armsx2.ui.xmb

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import com.armsx2.GameArt
import com.armsx2.GameInfo
import com.armsx2.i18n.str
import com.armsx2.ui.common.SystemPickers
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** The largest picture or song taken as a game's own art. */
internal const val GAME_ART_MAX_BYTES = 64L * 1024 * 1024

/**
 * A game's own icon, background and music in the XMB (GameArt), from its options (Triangle): change
 * each from a file, or go back to the game's own. Picked in the XMB's file browser, or the system's
 * picker where the browser cannot be used.
 */
internal class XmbGameArt(
    private val controller: XmbController,
    private val picker: XmbPicker,
    private val system: (GameInfo, GameArt.Kind) -> Unit,
    private val take: (GameInfo, GameArt.Kind, () -> Pair<ByteArray, String>?) -> Unit,
    private val clear: (GameInfo, GameArt.Kind) -> Unit,
    private val words: Words,
) {
    class Words(
        val menu: String,
        val cover: String,
        val background: String,
        val music: String,
        val coverReset: String,
        val backgroundReset: String,
        val musicReset: String,
    )

    /** The row in a game's options that opens the art choices. Null for a game with no serial. */
    fun option(game: GameInfo, title: String): XmbOption? =
        if (!GameArt.allowed(game.serial)) null else XmbOption(words.menu) { open(game, title) }

    private fun open(game: GameInfo, title: String) {
        val s = game.serial
        controller.options = XmbController.Options(
            title,
            listOfNotNull(
                XmbOption(words.cover) { choose(game, GameArt.Kind.COVER, words.cover) },
                XmbOption(words.background) { choose(game, GameArt.Kind.BACKGROUND, words.background) },
                XmbOption(words.music) { choose(game, GameArt.Kind.MUSIC, words.music) },
                if (GameArt.has(s, GameArt.Kind.COVER)) XmbOption(words.coverReset) { clear(game, GameArt.Kind.COVER) } else null,
                if (GameArt.has(s, GameArt.Kind.BACKGROUND)) XmbOption(words.backgroundReset) { clear(game, GameArt.Kind.BACKGROUND) } else null,
                if (GameArt.has(s, GameArt.Kind.MUSIC)) XmbOption(words.musicReset) { clear(game, GameArt.Kind.MUSIC) } else null,
            ),
        )
    }

    private fun choose(game: GameInfo, kind: GameArt.Kind, title: String) {
        val music = kind == GameArt.Kind.MUSIC
        picker.pick(
            "game.art.${kind.stem}.${game.uri}", title,
            if (music) XmbIcon("explore_category_music", "item_tex_music_folder", "🎵") else XmbIcon("explore_category_photo", "photo_tex_default", "🖼"),
            if (music) GameArt.MUSIC_EXTENSIONS else GameArt.IMAGE_EXTENSIONS,
            if (music) XmbIcon("explore_category_music", "music_tex_default", "🎵") else XmbIcon("explore_category_photo", "photo_tex_default", "🖼"),
            system = { system(game, kind) },
        ) { files ->
            val f = files.firstOrNull() ?: return@pick
            take(game, kind) { if (f.length() in 1..GAME_ART_MAX_BYTES) f.readBytes() to f.extension else null }
        }
    }
}

/** [uri]'s bytes and extension, for a picture or song picked through the system's picker. IO thread. */
internal fun readPickedArt(context: android.content.Context, uri: Uri): Pair<ByteArray, String>? {
    val name = artPickedName(context, uri) ?: uri.lastPathSegment.orEmpty()
    val ext = name.substringAfterLast('.', "").ifEmpty {
        context.contentResolver.getType(uri)?.substringAfter('/')?.substringBefore(';').orEmpty()
    }
    val bytes = context.contentResolver.openInputStream(uri)?.use { input ->
        val out = java.io.ByteArrayOutputStream()
        val buf = ByteArray(64 * 1024)
        var total = 0L
        while (true) {
            val n = input.read(buf)
            if (n < 0) break
            total += n
            if (total > GAME_ART_MAX_BYTES) return null
            out.write(buf, 0, n)
        }
        out.toByteArray()
    } ?: return null
    return bytes to ext
}

private fun artPickedName(context: android.content.Context, uri: Uri): String? = runCatching {
    context.contentResolver.query(uri, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
        if (c.moveToFirst()) c.getString(0) else null
    }
}.getOrNull()

@Composable
internal fun rememberXmbGameArt(controller: XmbController): XmbGameArt {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val picker = rememberXmbPicker(controller)
    var pending by remember { mutableStateOf<Pair<GameInfo, GameArt.Kind>?>(null) }
    val words = XmbGameArt.Words(
        menu = str("games.art"),
        cover = str("games.art.cover"),
        background = str("games.art.background"),
        music = str("games.art.music"),
        coverReset = str("games.art.cover.reset"),
        backgroundReset = str("games.art.background.reset"),
        musicReset = str("games.art.music.reset"),
    )
    fun take(game: GameInfo, kind: GameArt.Kind, read: () -> Pair<ByteArray, String>?) {
        scope.launch {
            val done = withContext(Dispatchers.IO) {
                runCatching { read() }.getOrNull()?.let { (bytes, ext) -> GameArt.set(game.serial, kind, bytes, ext) } == true
            }
            if (!done) XmbSounds.play(XmbSounds.Sfx.ERROR)
        }
    }
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        val (game, kind) = pending ?: return@rememberLauncherForActivityResult
        pending = null
        if (uri != null) take(game, kind) { readPickedArt(context, uri) }
    }
    return XmbGameArt(
        controller,
        picker,
        system = { game, kind ->
            pending = game to kind
            val types = if (kind == GameArt.Kind.MUSIC) arrayOf("audio/*") else arrayOf("image/*")
            SystemPickers.launchWithFallback(launcher, types) { pending = null }
        },
        take = ::take,
        clear = { game, kind -> scope.launch { withContext(Dispatchers.IO) { GameArt.clear(game.serial, kind) } } },
        words = words,
    )
}
