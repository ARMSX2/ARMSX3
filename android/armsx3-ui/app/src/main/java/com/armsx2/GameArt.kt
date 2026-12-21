package com.armsx2

import androidx.compose.runtime.mutableIntStateOf
import java.io.File

/**
 * A player's own icon, background and music for a game, for titles that ship without them (homebrew
 * ports) or whose own the player wants to replace. Kept in the app's files under the game's serial,
 * never in the game's folder or disc image: the game never sees them, and taking one away brings the
 * game's own straight back.
 *
 * Each kind is one file whose name carries when it was set (cover-<ms>.png), so a new picture is never
 * mistaken for the one an image loader still holds for the old name.
 */
object GameArt {
    enum class Kind(val stem: String) { COVER("cover"), BACKGROUND("background"), MUSIC("music") }

    /** Bumped on every change, so what shows a game's art reads it again. */
    val version = mutableIntStateOf(0)

    private fun root(): File = File(Pasx2Application.appContext.filesDir, "game-art")

    private fun dirFor(serial: String?): File? =
        serial?.trim()?.takeIf { it.isNotEmpty() && it.all { c -> c.isLetterOrDigit() || c == '-' || c == '_' } }
            ?.let { File(root(), it.uppercase()) }

    fun file(serial: String?, kind: Kind): File? {
        val dir = dirFor(serial) ?: return null
        return dir.listFiles { f -> f.isFile && f.name.startsWith(kind.stem + "-") }?.maxByOrNull { it.name }
    }

    fun has(serial: String?, kind: Kind): Boolean = file(serial, kind) != null

    /** Whether [serial] can have art of its own: a game without a serial has nothing to keep it under. */
    fun allowed(serial: String?): Boolean = dirFor(serial) != null

    /**
     * Keeps [bytes] as [serial]'s [kind], with [extension] (lower case, no dot) from the picked file.
     * False when it could not be written. IO thread.
     */
    fun set(serial: String?, kind: Kind, bytes: ByteArray, extension: String): Boolean {
        val dir = dirFor(serial) ?: return false
        if (bytes.isEmpty() || !dir.isDirectory && !dir.mkdirs()) return false
        val ext = extension.lowercase().filter { it.isLetterOrDigit() }.take(5).ifEmpty { "bin" }
        val out = File(dir, "${kind.stem}-${System.currentTimeMillis()}.$ext")
        val tmp = File(dir, out.name + ".tmp")
        val ok = runCatching { tmp.writeBytes(bytes); tmp.renameTo(out) }.getOrDefault(false)
        if (!ok) {
            tmp.delete()
            return false
        }
        dir.listFiles { f -> f.isFile && f.name.startsWith(kind.stem + "-") && f != out }?.forEach { it.delete() }
        version.intValue++
        return true
    }

    /** Takes [serial]'s own [kind] away, so the game's own shows again. IO thread. */
    fun clear(serial: String?, kind: Kind) {
        val dir = dirFor(serial) ?: return
        dir.listFiles { f -> f.isFile && f.name.startsWith(kind.stem + "-") }?.forEach { it.delete() }
        if (dir.listFiles()?.isEmpty() == true) dir.delete()
        version.intValue++
    }

    /** The extensions offered for each kind in the file browser. */
    val IMAGE_EXTENSIONS = setOf("png", "jpg", "jpeg", "webp")
    val MUSIC_EXTENSIONS = setOf("mp3", "ogg", "opus", "flac", "wav", "m4a", "aac", "at3")
}
