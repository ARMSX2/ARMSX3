package com.armsx3

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.view.KeyEvent
import androidx.compose.runtime.mutableIntStateOf
import androidx.core.content.edit
import com.armsx2.EmuState
import com.armsx2.runtime.MainActivityRuntime
import java.io.File

/**
 * "Always fire" for the Namco light-gun games: a per-game switch (the game's Arcade settings, the
 * pause menu, or R3 while playing). While it's on and the game is running (not paused), the gun
 * triggers are pulled on their own, about 10 times a second (Razing Storm: held down, see [HOLD]),
 * so nobody has to hold a trigger through a whole run.
 *
 * Which triggers:
 * - Razing Storm: only the 1P fire. Its second gun slot is the pedal, not a gun.
 * - Dark Escape, Deadstorm Pirates, Sailor Zombie: the 1P and 2P fire. One player holds both guns
 *   (left stick = 1P gun, right stick = 2P gun), so both fire.
 *
 * The pulses go on the button each fire action is bound to: the player's Arcade Controls choice,
 * or the shipped layout. Nothing changes in the core or the usio files.
 *
 * Arcade support ported from cAmSX3 by Psy3d (https://github.com/Psy3d/cAmSX3).
 */
object AutoFire {
    private const val PREF = "arcade.autoFire."
    private const val PHASE_MS = 50L

    /** Gun game title ID -> the Arcade Controls actions that fire. */
    private val SHOOTERS = mapOf(
        "DE4D00000" to listOf("p1fire", "p2fire"),
        "DPSE00000" to listOf("p1fire", "p2fire"),
        "SZAKB0000" to listOf("p1fire", "p2fire"),
        "RZST00000" to listOf("fire"),
    )

    /** Games whose guns are full auto: the trigger is held down, not pulsed (pulsing made Razing
     *  Storm fire slowly). The others need pulses (semi-auto shots). */
    private val HOLD = setOf("RZST00000")

    // Bumped on every toggle so the settings rows redraw.
    val revision = mutableIntStateOf(0)

    private fun key(id: String?): String? = id?.let { i -> SHOOTERS.keys.firstOrNull { it.equals(i, ignoreCase = true) } }

    fun supports(id: String?): Boolean = key(id) != null

    fun enabled(id: String?): Boolean {
        val k = key(id) ?: return false
        return runCatching { MainActivityRuntime.prefs.getBoolean(PREF + k, false) }.getOrDefault(false)
    }

    fun toggle(id: String?): Boolean {
        val k = key(id) ?: return false
        set(k, !enabled(k))
        return true
    }

    /** Sets [id]'s Always fire; when that game is running, it takes effect at once. */
    fun set(id: String?, on: Boolean) {
        val k = key(id) ?: return
        MainActivityRuntime.prefs.edit { putBoolean(PREF + k, on) }
        if (runningId == k) live = on
        revision.intValue++
    }

    // --- runtime ---

    private val handler = Handler(Looper.getMainLooper())
    @Volatile private var codes: IntArray = IntArray(0)
    @Volatile private var down = false

    // True while Always fire is driving [codes] (on, game running, no menu over it).
    @Volatile private var driving = false
    // The real trigger(s) the player is pressing right now, and the end of a "re-pull".
    private val realDown = java.util.Collections.synchronizedSet(HashSet<Int>())
    @Volatile private var repullUntil = 0L
    /** How long a re-pull lets go: long enough for the game to read the trigger as up
     *  (it polls the I/O board about every 28 ms). */
    private const val REPULL_MS = 120L

    /**
     * Every real pad, key and touch press goes through here first (NativeApp.setPadButton*). Returns
     * true when Always fire takes it, so the caller sends nothing.
     *
     * While Always fire drives a trigger, the real one would fight it: every stick move carries a
     * resting trigger axis that released the held trigger mid-aim (single pulls instead of a
     * machine gun). And a held trigger never "pulls", but Razing Storm starts and continues on a
     * pull, so with the trigger held from boot the game looked dead (the board passed every button,
     * the game just never saw a pull). So: real releases are dropped,
     * and a real pull becomes a re-pull: let go for [REPULL_MS], then hold again.
     */
    fun takeRealInput(port: Int, code: Int, pressed: Boolean): Boolean {
        if (port != 0 || !codes.contains(code)) return false
        val wasDown = if (pressed) !realDown.add(code) else { realDown.remove(code); false }
        if (!driving) return false
        if (hold && pressed && !wasDown) {
            repullUntil = android.os.SystemClock.uptimeMillis() + REPULL_MS
            runCatching { Rpcs3Bridge.setPadButton(0, code, 0, false) }
            down = false
        }
        return true
    }

    // The running gun game, and whether its Always fire is on right now. Stage selects (Dark Escape,
    // Deadstorm Pirates) need it off, so it can be flipped in play with [IN_GAME_KEY].
    @Volatile private var runningId: String? = null
    @Volatile private var live = false
    @Volatile private var keyFree = false
    @Volatile private var hold = false

    /** Right stick click (R3), the same in all four. X was out: Razing Storm's pedal uses Square.
     *  R3 was Service (a free credit), which these four give up; Coin stays on L3. */
    const val IN_GAME_KEY = KeyEvent.KEYCODE_BUTTON_THUMBR

    /** True when [keyCode] is the in-game Always fire switch for the gun game that's running. */
    fun isInGameToggle(keyCode: Int): Boolean = keyCode == IN_GAME_KEY && runningId != null && keyFree

    /** Flip Always fire for the running gun game. The choice is saved, so the settings show it too. */
    fun toggleInGame(): Boolean? {
        val id = runningId ?: return null
        toggle(id)
        live = enabled(id)
        return live
    }

    private val tick = object : Runnable {
        override fun run() {
            val active = live && MainActivityRuntime.eState.value == EmuState.RUNNING &&
                !com.armsx2.ui.WindowImpl.overlayVisible.value
            driving = active
            if (active && hold) {
                if (android.os.SystemClock.uptimeMillis() < repullUntil) {
                    // A re-pull is letting go (see takeRealInput).
                    if (down) press(false)
                    down = false
                } else {
                    // Re-sent every tick, so nothing else can drop the hold for long.
                    down = true
                    press(true)
                }
            } else if (active) {
                down = !down
                press(down)
            } else if (down) {
                // Let go, but not of a trigger the player is holding for real right now.
                down = false
                codes.forEach { if (!realDown.contains(it)) runCatching { Rpcs3Bridge.setPadButton(0, it, 0, false) } }
            }
            handler.postDelayed(this, PHASE_MS)
        }
    }

    private fun press(pressed: Boolean) {
        codes.forEach { runCatching { Rpcs3Bridge.setPadButton(0, it, 0, pressed) } }
    }

    /** Before a boot: get ready if [bootPath] is a gun game; pulse at once if its Always fire is on. */
    fun arm(context: Context, configDir: File, bootPath: String) {
        handler.post {
            stopTicking()
            val id = key(ArcadeGames.idInPath(bootPath)) ?: return@post
            val buttons = SHOOTERS.getValue(id).mapNotNull { ArcadeControls.boundButton(context, id, it) }
            codes = buttons.mapNotNull { keycodeFor(it) }.distinct().toIntArray()
            if (codes.isEmpty()) return@post
            // R3 stays the game's if the player moved any action other than Service onto it.
            val game = ArcadeControls.games.firstOrNull { it.id.equals(id, ignoreCase = true) }
            keyFree = game?.actions?.none { it.key != "service" && ArcadeControls.boundButton(context, id, it.key) == "R3" } ?: false
            runningId = id
            live = enabled(id)
            hold = id in HOLD
            ArcadePack.log(configDir, "Always fire: $id ${if (hold) "holds" else "pulls"} ${buttons.joinToString { ArcadeControls.label(it) }}" +
                " (${if (live) "on" else "off"}; R3 toggles in play: $keyFree)")
            handler.post(tick)
        }
    }

    /** After a game stops. */
    fun disarm() {
        handler.post { stopTicking() }
    }

    private fun stopTicking() {
        handler.removeCallbacks(tick)
        if (down) press(false)
        down = false
        driving = false
        repullUntil = 0L
        realDown.clear()
        codes = IntArray(0)
        runningId = null
        live = false
        keyFree = false
        hold = false
    }

    /** A usio.yml pad button name to the Android keycode the bridge takes (A = Cross, as in Rpcs3Bridge). */
    internal fun keycodeFor(button: String): Int? = when (button) {
        "Cross" -> KeyEvent.KEYCODE_BUTTON_A
        "Circle" -> KeyEvent.KEYCODE_BUTTON_B
        "Square" -> KeyEvent.KEYCODE_BUTTON_X
        "Triangle" -> KeyEvent.KEYCODE_BUTTON_Y
        "L1" -> KeyEvent.KEYCODE_BUTTON_L1
        "R1" -> KeyEvent.KEYCODE_BUTTON_R1
        "L2" -> KeyEvent.KEYCODE_BUTTON_L2
        "R2" -> KeyEvent.KEYCODE_BUTTON_R2
        "L3" -> KeyEvent.KEYCODE_BUTTON_THUMBL
        "R3" -> KeyEvent.KEYCODE_BUTTON_THUMBR
        "Start" -> KeyEvent.KEYCODE_BUTTON_START
        "Select" -> KeyEvent.KEYCODE_BUTTON_SELECT
        "D-Pad Up" -> KeyEvent.KEYCODE_DPAD_UP
        "D-Pad Down" -> KeyEvent.KEYCODE_DPAD_DOWN
        "D-Pad Left" -> KeyEvent.KEYCODE_DPAD_LEFT
        "D-Pad Right" -> KeyEvent.KEYCODE_DPAD_RIGHT
        else -> null
    }
}
