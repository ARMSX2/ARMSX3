package com.armsx3

import android.content.Context
import java.io.File

/**
 * Arcade Controls for cAm romset 3.0. Its games read the pad themselves, with fixed buttons, so the
 * core's usio files change nothing there. The player's choices are put on the pad instead: the button
 * they press is passed on as the button the game has built in. The buttons built in are the ones
 * shipped for romset 2.0, so without a choice next to nothing is changed.
 *
 * Off (null) for romset 2.0 and every other game: those keep using usio_<ID>.yml.
 *
 * From cAmSX3 by Psy3d (https://github.com/Psy3d/cAmSX3).
 */
object PadRemap {
    /** Per pad: keycode pressed -> keycodes the game gets. */
    @Volatile private var maps: List<Map<Int, IntArray>>? = null
    /** Per pad: keycode the game gets -> the pressed ones holding it down. */
    private val held = List(2) { HashMap<Int, HashSet<Int>>() }

    /** Before a boot: [romset] is the one of the game in [bootPath], or null. */
    fun arm(context: Context, configDir: File, bootPath: String, romset: String?) {
        disarm()
        val id = ArcadeGames.idInPath(bootPath) ?: return
        if (romset != Romset.V3) return
        val found = List(2) { port ->
            runCatching { ArcadeControls.padMap(context, id, port) }.getOrDefault(emptyMap())
                .mapNotNull { (from, to) ->
                    AutoFire.keycodeFor(from)?.let { it to to.mapNotNull(AutoFire::keycodeFor).toIntArray() }
                }.toMap()
        }
        if (found.any { it.isNotEmpty() }) maps = found
        ArcadePack.log(configDir, "Arcade Controls: $id is romset 3.0, ${found.sumOf { it.size }} buttons passed on by the app")
    }

    fun disarm() {
        maps = null
        synchronized(held) { held.forEach { it.clear() } }
    }

    /** What the game gets for a press of [code] on [port]: calls [send] and returns true, or returns
     *  false for "as it is". A button of the game stays down until everything holding it is let go. */
    fun send(port: Int, code: Int, range: Int, pressed: Boolean, send: (Int, Int, Boolean) -> Unit): Boolean {
        val targets = maps?.getOrNull(port)?.get(code) ?: return false
        targets.forEach { target ->
            val down = synchronized(held) {
                val by = held[port].getOrPut(target) { HashSet() }
                if (pressed) by.add(code) else by.remove(code)
                by.isNotEmpty()
            }
            if (pressed) send(target, range, true) else if (!down) send(target, 0, false)
        }
        return true
    }
}
