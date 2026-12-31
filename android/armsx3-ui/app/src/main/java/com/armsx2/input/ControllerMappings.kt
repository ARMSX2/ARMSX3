package com.armsx2.input

import android.content.SharedPreferences
import android.view.KeyEvent
import androidx.compose.runtime.mutableStateOf
import com.armsx2.runtime.MainActivityRuntime
import androidx.core.content.edit
import org.json.JSONObject
import java.io.File

object ControllerMappings {
    data class Action(
        val id: String,
        val label: String,
        val targetKeyCode: Int,
        val defaultPhysicalKeyCode: Int,
    )

    val actions = listOf(
        Action("dpad_up", "D-Pad Up", KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_UP),
        Action("dpad_down", "D-Pad Down", KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_DPAD_DOWN),
        Action("dpad_left", "D-Pad Left", KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_LEFT),
        Action("dpad_right", "D-Pad Right", KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.KEYCODE_DPAD_RIGHT),
        Action("cross", "Cross", KeyEvent.KEYCODE_BUTTON_A, KeyEvent.KEYCODE_BUTTON_A),
        Action("circle", "Circle", KeyEvent.KEYCODE_BUTTON_B, KeyEvent.KEYCODE_BUTTON_B),
        Action("square", "Square", KeyEvent.KEYCODE_BUTTON_X, KeyEvent.KEYCODE_BUTTON_X),
        Action("triangle", "Triangle", KeyEvent.KEYCODE_BUTTON_Y, KeyEvent.KEYCODE_BUTTON_Y),
        Action("l1", "L1", KeyEvent.KEYCODE_BUTTON_L1, KeyEvent.KEYCODE_BUTTON_L1),
        Action("r1", "R1", KeyEvent.KEYCODE_BUTTON_R1, KeyEvent.KEYCODE_BUTTON_R1),
        Action("l2", "L2", KeyEvent.KEYCODE_BUTTON_L2, KeyEvent.KEYCODE_BUTTON_L2),
        Action("r2", "R2", KeyEvent.KEYCODE_BUTTON_R2, KeyEvent.KEYCODE_BUTTON_R2),
        Action("l3", "L3", KeyEvent.KEYCODE_BUTTON_THUMBL, KeyEvent.KEYCODE_BUTTON_THUMBL),
        Action("r3", "R3", KeyEvent.KEYCODE_BUTTON_THUMBR, KeyEvent.KEYCODE_BUTTON_THUMBR),
        Action("select", "Select", KeyEvent.KEYCODE_BUTTON_SELECT, KeyEvent.KEYCODE_BUTTON_SELECT),
        Action("start", "Start", KeyEvent.KEYCODE_BUTTON_START, KeyEvent.KEYCODE_BUTTON_START),
        // The DualShock2 Analog/mode button. Target 200 -> native PAD_ANALOG
        // (see native-lib.cpp setPadButton). UNBOUND by default — there's no
        // standard Android keycode for it, so the user binds a button. Lets the
        // few games that require the analog toggle (e.g. Driving Emotion Type-S)
        // actually enable their sticks. Parity with desktop PCSX2.
        Action("analog", "Analog (toggle)", 200, KeyEvent.KEYCODE_UNKNOWN),
        // ---- PS2 analog-stick DIRECTIONS as bindable targets (AetherSX2-style) ----
        // Any physical input — button, trigger, or another stick's direction — can be
        // bound to SEND a PS2 stick direction (e.g. physical L2 -> R-Stick Down for
        // Burnout 3 boost-camera setups). Targets are the native analog codes 110-123;
        // a digital source gives full deflection, an analog trigger stays proportional
        // (sendTrigger resolves through targetForPhysical), and a physical stick
        // direction source is driven proportionally in dispatchStickDirBindings.
        // UNBOUND by default — zero change unless the user binds them. NOTE: binding
        // e.g. physical L2 here does NOT auto-clear the PS2 L2 row; targetForPhysical
        // returns the FIRST action bound to a physical key, so users should Clear the
        // button row they're stealing from (the row description says so).
        Action("ls_up", "L-Stick Up (send)", 110, KeyEvent.KEYCODE_UNKNOWN),
        Action("ls_down", "L-Stick Down (send)", 112, KeyEvent.KEYCODE_UNKNOWN),
        Action("ls_left", "L-Stick Left (send)", 113, KeyEvent.KEYCODE_UNKNOWN),
        Action("ls_right", "L-Stick Right (send)", 111, KeyEvent.KEYCODE_UNKNOWN),
        Action("rs_up", "R-Stick Up (send)", 120, KeyEvent.KEYCODE_UNKNOWN),
        Action("rs_down", "R-Stick Down (send)", 122, KeyEvent.KEYCODE_UNKNOWN),
        Action("rs_left", "R-Stick Left (send)", 123, KeyEvent.KEYCODE_UNKNOWN),
        Action("rs_right", "R-Stick Right (send)", 121, KeyEvent.KEYCODE_UNKNOWN),
        // ---- SIXAXIS motion on a button (Dolphin-style motion mapping) ----
        // Not buttons: MotionButtons moves the controller's motion sensors while these are held,
        // or plays the gesture once (flicks). UNBOUND by default. Codes 300-308 never reach the
        // core as buttons; the input paths hand them to MotionButtons. Listed in the Motion section
        // of Controls, so the labels leave out the word.
        Action("motion_flick_up", "Flick Up", MotionButtons.FLICK_UP, KeyEvent.KEYCODE_UNKNOWN),
        Action("motion_flick_down", "Flick Down", MotionButtons.FLICK_DOWN, KeyEvent.KEYCODE_UNKNOWN),
        Action("motion_shake", "Shake", MotionButtons.SHAKE, KeyEvent.KEYCODE_UNKNOWN),
        Action("motion_tilt_left", "Tilt Left", MotionButtons.TILT_LEFT, KeyEvent.KEYCODE_UNKNOWN),
        Action("motion_tilt_right", "Tilt Right", MotionButtons.TILT_RIGHT, KeyEvent.KEYCODE_UNKNOWN),
        Action("motion_tilt_forward", "Tilt Forward", MotionButtons.TILT_FORWARD, KeyEvent.KEYCODE_UNKNOWN),
        Action("motion_tilt_back", "Tilt Back", MotionButtons.TILT_BACK, KeyEvent.KEYCODE_UNKNOWN),
        Action("motion_turn_left", "Turn Left", MotionButtons.TURN_LEFT, KeyEvent.KEYCODE_UNKNOWN),
        Action("motion_turn_right", "Turn Right", MotionButtons.TURN_RIGHT, KeyEvent.KEYCODE_UNKNOWN),
    )

    /** The actions that press something on the pad, for the button mapping lists. */
    val buttonActions get() = actions.filter { it.targetKeyCode !in MotionButtons.CODES }

    /** The motion actions (MotionButtons), which the Controls screens list in a section of their own. */
    val motionActions get() = actions.filter { it.targetKeyCode in MotionButtons.CODES }

    // ---- Analog stick remapping (physical sticks → digital PS2 inputs) ----
    // Lets a physical stick drive the D-pad or the face buttons instead of the PS2
    // analog stick — handy for fighting games on analog-centric pads (e.g. left
    // stick = D-pad). Global, like the button bindings; persisted in MainActivityRuntime.prefs.
    enum class StickMode(val id: String, val label: String) {
        ANALOG("analog", "Analog"),
        FACE("face", "Face"),
        // Drive the PS2 digital D-pad (codes 19-22) from this analog stick — the fixed
        // "stick as D-pad" preset (the nightly's default for Nintendo Joy-Cons, whose
        // solo d-pad often can't be bound directly). Opt-in: nothing changes for other
        // controllers unless a user picks it. Handled by the single d-pad owner
        // (dispatchDpadCombined) so it can't fight the physical HAT.
        DPAD("dpad", "D-Pad"),
        // Per-direction binding: each direction sends any PS2 button (incl. d-pad),
        // captured by "Press a button". This supersedes the old fixed D-Pad preset.
        CUSTOM("custom", "Custom"),
    }

    // ---- Per-player bindings (local co-op) ---------------------------------
    // P1 (0) keeps the existing prefs keys byte-for-byte (empty prefix), so
    // single-player users see ZERO change; P2 (1) namespaces under "p2.". Only
    // WHICH physical button maps to WHICH PS2 button is per-player (button binds,
    // stick mode, custom stick codes). Controller FEEL (sensitivity / accel /
    // deadzone / d-pad-as-left-stick) and SYSTEM hotkeys stay global.
    const val P1 = 0
    const val P2 = 1
    // Mapping tier by unified pad slot. Every one of the PS3's seven ports gets its
    // own remap tier, because they are all real ports -- unlike the PS2, where slots
    // 2-7 only existed behind a multitap accessory and therefore shared P1's config.
    //
    // The key shape is unchanged for the two players that already had one: P1 keeps
    // the bare keys and P2 keeps "p2.", so existing mappings survive the upgrade.
    // This is the single chokepoint every per-player lookup (targetForPhysical, stick
    // modes, turbo, custom-stick) routes through.
    private fun playerPrefix(player: Int) =
        if (player <= 0) "" else "p${player + 1}."

    /** Clamp a pad port to a real tier. Guards the runtime arrays against a port outside
     *  0..MAX_PADS-1; an out-of-range pad plays on P1's bindings rather than crashing. */
    private fun tierFor(player: Int) = player.coerceIn(0, PadRouter.MAX_PADS - 1)

    // ---- Per-game scope (issue #246) --------------------------------------
    // The INPUT-MAPPING layer — button binds, stick modes, custom stick codes —
	// may be overridden PER GAME, mirroring how renderer/touch already go
	// per-serial. Global keys stay the baseline (single-player users unchanged);
	// a per-game override lives under "game.<serial>." and shadows the global
	// value for that serial ONLY.
	//
	// Stick FEEL (curve/deadzone/outer/anti-deadzone/sensitivity/accel) was
	// deliberately GLOBAL here at first, on the reasoning that it describes the
	// physical pad. That held for deadzone, which is about the hardware, but not
	// for the rest: the response curve exists to tame one game's over-sensitive
	// aiming (its own description names GTA: San Andreas), and a camera-stick
	// sensitivity that suits a shooter is wrong for a racer. Users set it per game,
	// found it silently moved the global value, and reported it. Now scoped like
	// every other row in that tab. Rumble / invert / dpad-as-lstick stay global —
	// those really are pad properties.
    private fun gameKey(serial: String, baseKey: String) = "game.$serial.$baseKey"
    private fun scopedKey(baseKey: String, serial: String?) =
        if (serial.isNullOrEmpty()) baseKey else gameKey(serial, baseKey)

    /** Serial of the running game whose overrides apply at RUNTIME (input
     *  dispatch), or null in menus so use falls back to global. */
    private fun runtimeSerial(): String? = MainActivityRuntime.currentGame.value?.serial?.takeIf { it.isNotEmpty() }

    /** Read an int pref: per-game override (for the active game) first, else global. */
    private fun resolveInt(baseKey: String, default: Int): Int {
        val s = runtimeSerial()
        if (s != null) {
            val gk = gameKey(s, baseKey)
            if (MainActivityRuntime.prefs.contains(gk)) return MainActivityRuntime.prefs.getInt(gk, default)
        }
        return MainActivityRuntime.prefs.getInt(baseKey, default)
    }

    /** Read a string pref: per-game override first, else global. */
    private fun resolveString(baseKey: String, default: String): String {
        val s = runtimeSerial()
        if (s != null) MainActivityRuntime.prefs.getString(gameKey(s, baseKey), null)?.let { return it }
        return MainActivityRuntime.prefs.getString(baseKey, default) ?: default
    }

    /** Read a boolean pref: per-game override (for the active game) first, else global. */
    private fun resolveBoolean(baseKey: String, default: Boolean): Boolean {
        val s = runtimeSerial()
        if (s != null) {
            val gk = gameKey(s, baseKey)
            if (MainActivityRuntime.prefs.contains(gk)) return MainActivityRuntime.prefs.getBoolean(gk, default)
        }
        return MainActivityRuntime.prefs.getBoolean(baseKey, default)
    }

    /** Scope-explicit int read for the Pad UI: the override at [serial]'s tier if
     *  present, else the global baseline (so a fresh per-game row shows the
     *  inherited value instead of blank). serial=null reads the global tier. */
    private fun scopedInt(baseKey: String, serial: String?, default: Int): Int {
        val key = scopedKey(baseKey, serial)
        if (MainActivityRuntime.prefs.contains(key)) return MainActivityRuntime.prefs.getInt(key, default)
        return MainActivityRuntime.prefs.getInt(baseKey, default)
    }

    /** Scope-explicit boolean read for the Pad UI: the override at [serial]'s tier if
     *  present, else the global baseline. serial=null reads the global tier. */
    private fun scopedBoolean(baseKey: String, serial: String?, default: Boolean): Boolean {
        val key = scopedKey(baseKey, serial)
        if (MainActivityRuntime.prefs.contains(key)) return MainActivityRuntime.prefs.getBoolean(key, default)
        return MainActivityRuntime.prefs.getBoolean(baseKey, default)
    }

    private const val KEY_LSTICK = "pad.lstick.mode"
    private const val KEY_RSTICK = "pad.rstick.mode"

    private fun stickModeFromId(id: String?): StickMode =
        StickMode.entries.firstOrNull { it.id == id } ?: StickMode.ANALOG

    // Runtime (per-game aware): used by the input dispatcher.
    fun leftStickMode(player: Int = 0): StickMode =
        stickModeFromId(resolveString(playerPrefix(player) + KEY_LSTICK, StickMode.ANALOG.id))
    fun rightStickMode(player: Int = 0): StickMode =
        stickModeFromId(resolveString(playerPrefix(player) + KEY_RSTICK, StickMode.ANALOG.id))
    /** Mode for the left (true) or right (false) stick — used by the dispatcher. */
    fun stickModeFor(left: Boolean, player: Int = 0): StickMode =
        if (left) leftStickMode(player) else rightStickMode(player)

    // Scope-explicit (Pad UI): read/edit the global tier (serial=null) or a per-game tier.
    fun leftStickModeScope(player: Int, serial: String?): StickMode =
        stickModeFromId(MainActivityRuntime.prefs.getString(scopedKey(playerPrefix(player) + KEY_LSTICK, serial), null)
            ?: MainActivityRuntime.prefs.getString(playerPrefix(player) + KEY_LSTICK, StickMode.ANALOG.id))
    fun rightStickModeScope(player: Int, serial: String?): StickMode =
        stickModeFromId(MainActivityRuntime.prefs.getString(scopedKey(playerPrefix(player) + KEY_RSTICK, serial), null)
            ?: MainActivityRuntime.prefs.getString(playerPrefix(player) + KEY_RSTICK, StickMode.ANALOG.id))
    fun setLeftStickMode(m: StickMode, player: Int = 0, serial: String? = null) =
        MainActivityRuntime.prefs.edit {
            putString(
                scopedKey(
                    playerPrefix(player) + KEY_LSTICK,
                    serial
                ), m.id
            )
        }

    fun setRightStickMode(m: StickMode, player: Int = 0, serial: String? = null) =
        MainActivityRuntime.prefs.edit {
            putString(
                scopedKey(
                    playerPrefix(player) + KEY_RSTICK,
                    serial
                ), m.id
            )
        }

    // ---- Per-stick axis correction (invert / swap) ------------------------
    // Fixes pads whose stick reads rotated or mirrored — e.g. a right stick where
    // "down is up and left is right". Applied to the RAW axis values before any
    // mode dispatch, so it corrects Analog, Face AND Custom modes alike. Swap is
    // applied first, then the inverts. Follows the SAME Global/per-game scope as
    // stick modes and binds (issue #246): the global value is the baseline, and a
    // per-game override shadows it for that serial only — a user reported inverting
    // one game's right stick flipped every game because these wrote global outright.
    private const val KEY_LSTICK_INVX = "pad.lstick.invertX"
    private const val KEY_LSTICK_INVY = "pad.lstick.invertY"
    private const val KEY_LSTICK_SWAP = "pad.lstick.swapXY"
    private const val KEY_RSTICK_INVX = "pad.rstick.invertX"
    private const val KEY_RSTICK_INVY = "pad.rstick.invertY"
    private const val KEY_RSTICK_SWAP = "pad.rstick.swapXY"
    private fun invXKey(left: Boolean) = if (left) KEY_LSTICK_INVX else KEY_RSTICK_INVX
    private fun invYKey(left: Boolean) = if (left) KEY_LSTICK_INVY else KEY_RSTICK_INVY
    private fun swapKey(left: Boolean) = if (left) KEY_LSTICK_SWAP else KEY_RSTICK_SWAP
    // Runtime (per-game aware): read by the input dispatcher / touch overlay.
    fun stickInvertX(left: Boolean): Boolean = resolveBoolean(invXKey(left), false)
    fun stickInvertY(left: Boolean): Boolean = resolveBoolean(invYKey(left), false)
    fun stickSwapXY(left: Boolean): Boolean = resolveBoolean(swapKey(left), false)
    // Scope-explicit (Pad UI): the override at [serial]'s tier if set, else the global baseline.
    fun stickInvertXScope(left: Boolean, serial: String?): Boolean = scopedBoolean(invXKey(left), serial, false)
    fun stickInvertYScope(left: Boolean, serial: String?): Boolean = scopedBoolean(invYKey(left), serial, false)
    fun stickSwapXYScope(left: Boolean, serial: String?): Boolean = scopedBoolean(swapKey(left), serial, false)
    fun setStickInvertX(left: Boolean, on: Boolean, serial: String? = null) =
        MainActivityRuntime.prefs.edit { putBoolean(scopedKey(invXKey(left), serial), on) }
    fun setStickInvertY(left: Boolean, on: Boolean, serial: String? = null) =
        MainActivityRuntime.prefs.edit { putBoolean(scopedKey(invYKey(left), serial), on) }
    fun setStickSwapXY(left: Boolean, on: Boolean, serial: String? = null) =
        MainActivityRuntime.prefs.edit { putBoolean(scopedKey(swapKey(left), serial), on) }

    // Make the physical D-pad drive the LEFT analog stick (full deflection) so it
    // works in games that only read the analog stick. While on, the D-pad no
    // longer sends digital d-pad presses in-game. Same Global/per-game scope as the
    // axis corrections above (it appears on the same per-game Pad screen).
    private const val KEY_DPAD_AS_LSTICK = "pad.dpadAsLeftStick"
    fun dpadAsLeftStick(): Boolean = runtimeBindings().dpadAsLeftStick // runtime (per-game aware)
    fun dpadAsLeftStickScope(serial: String?): Boolean = scopedBoolean(KEY_DPAD_AS_LSTICK, serial, false)
    fun setDpadAsLeftStick(on: Boolean, serial: String? = null) {
        MainActivityRuntime.prefs.edit { putBoolean(scopedKey(KEY_DPAD_AS_LSTICK, serial), on) }
        invalidateRuntimeCaches()
    }

    // ---- Analog stick response shaping (physical sticks → PS2 analog) ----
    // Sensitivity = a linear output scale. Acceleration = an exponential response
    // curve applied to the post-deadzone magnitude (0 = linear; higher = finer
    // control near center, ramping to full speed at full tilt). Global controller
    // feel, persisted in MainActivityRuntime.prefs; cached so the hot motion path avoids a lookup.
    //
    // PER-STICK since the feature batch that split them: every feel tunable exists
    // for the LEFT and RIGHT stick independently (tester feedback: lowering
    // sensitivity for camera aim also slowed walking). Storage = old key + ".l" /
    // ".r"; the OLD single key is the migration fallback, so an existing user's
    // tuned value carries over to BOTH sticks and nothing changes until they split.
    private const val KEY_STICK_SENS = "pad.stick.sensitivity"
    private const val KEY_STICK_ACCEL = "pad.stick.acceleration"
    const val STICK_SENS_MIN = 0.5f
    const val STICK_SENS_MAX = 2.0f
    const val STICK_ACCEL_MAX = 2.0f

    /** Per-stick float pref with migration: "<base>.l"/".r" if present, else the
     *  legacy single "<base>" key, else [def]. Cached per stick for the hot path. */
	private class PerStickPref(val baseKey: String, val def: Float, val lo: Float, val hi: Float) {
		@Volatile var cacheL = Float.NaN
		@Volatile var cacheR = Float.NaN
		// Which game the cached pair was resolved for. get() runs per input event, so it
		// cannot re-read prefs each time; the cache is dropped when the active game moves.
		// The sentinel differs from null (= library) so the first read always resolves.
		@Volatile var cachedFor: String? = "\u0000unset"
		fun key(left: Boolean) = baseKey + if (left) ".l" else ".r"
		fun get(left: Boolean): Float {
			val serial = runtimeSerial()
			if (serial != cachedFor) { cacheL = Float.NaN; cacheR = Float.NaN; cachedFor = serial }
			val c = if (left) cacheL else cacheR
			if (!c.isNaN()) return c
			val p = MainActivityRuntime.prefs
			// per-game override -> global per-stick -> legacy shared base key
			val v = (when {
				serial != null && p.contains(gameKey(serial, key(left))) ->
					p.getFloat(gameKey(serial, key(left)), def)
				p.contains(key(left)) -> p.getFloat(key(left), def)
				else -> p.getFloat(baseKey, def)
			}).coerceIn(lo, hi)
			if (left) cacheL = v else cacheR = v
			return v
		}
		fun set(left: Boolean, v: Float) {
			val c = v.coerceIn(lo, hi)
			if (left) cacheL = c else cacheR = c
			// Scope the write the same way the mapping rows do: per game only when the
			// overlay is in Game scope, global otherwise (including from the library).
			val serial = if (com.armsx2.ui.InGameOverlay.settingsScope.value ==
					com.armsx2.config.SettingsScope.Game) runtimeSerial() else null
			MainActivityRuntime.prefs.edit {
				putFloat(if (serial != null) gameKey(serial, key(left)) else key(left), c)
			}
			// Keep the cache consistent with whichever tier was just written.
			cachedFor = runtimeSerial()
		}
		fun forget() { cacheL = Float.NaN; cacheR = Float.NaN; cachedFor = "\u0000unset" }
		fun reset(edit: android.content.SharedPreferences.Editor) {
			edit.remove(baseKey).remove(key(true)).remove(key(false))
			runtimeSerial()?.let { edit.remove(gameKey(it, key(true))).remove(gameKey(it, key(false))) }
			cacheL = Float.NaN; cacheR = Float.NaN; cachedFor = "\u0000unset"
		}
    }
    private val prefStickSens = PerStickPref(KEY_STICK_SENS, 1.0f, STICK_SENS_MIN, STICK_SENS_MAX)
    private val prefStickAccel = PerStickPref(KEY_STICK_ACCEL, 0.0f, 0f, STICK_ACCEL_MAX)
    fun stickSensitivity(left: Boolean): Float = prefStickSens.get(left)
    fun setStickSensitivity(left: Boolean, v: Float) = prefStickSens.set(left, v)
    fun stickAcceleration(left: Boolean): Float = prefStickAccel.get(left)
    fun setStickAcceleration(left: Boolean, v: Float) = prefStickAccel.set(left, v)

    // Response curve: an EXTRA exponent applied to the post-deadzone stick magnitude, on top
    // of any acceleration (they compose). Tames twitchy hall-effect sticks (e.g. GTA:SA) —
    // small tilts get finer near center, full tilt still reaches 100%. Per-stick.
    // 0=Linear (unchanged), 1=Light, 2=Medium, 3=Strong.
    const val STICK_CURVE_COUNT = 4
    private val STICK_CURVE_GAMMA = floatArrayOf(0f, 0.5f, 1.0f, 2.0f)
    private const val KEY_STICK_CURVE = "pad.stick.responseCurve"
    private val prefStickCurve = PerStickPref(KEY_STICK_CURVE, 0f, 0f, (STICK_CURVE_COUNT - 1).toFloat())
    fun stickResponseCurve(left: Boolean): Int = prefStickCurve.get(left).toInt()
    fun setStickResponseCurve(left: Boolean, v: Int) = prefStickCurve.set(left, v.toFloat())
    fun stickCurveGamma(left: Boolean): Float =
        STICK_CURVE_GAMMA[stickResponseCurve(left).coerceIn(0, STICK_CURVE_COUNT - 1)]

    // App-side analog stick deadzone (fraction of travel ignored). Kept small by
    // default and user-adjustable down to 0 — handheld "switch" sticks have tiny
    // range, so a big deadzone wastes most of it. Output is re-normalized past the
    // deadzone (see MainActivityRuntime.shapeStickMag) so movement ramps smoothly from 0 instead
    // of jumping. Pairs with forcing the NATIVE pad deadzone to 0.
    private const val KEY_STICK_DZ = "pad.stick.deadzone"
    const val STICK_DZ_MAX = 0.40f
    private val prefStickDz = PerStickPref(KEY_STICK_DZ, 0.05f, 0f, STICK_DZ_MAX)
    fun stickDeadzone(left: Boolean): Float = prefStickDz.get(left)
    fun setStickDeadzone(left: Boolean, v: Float) = prefStickDz.set(left, v)

    // Outer (anti-)deadzone: fraction of travel near the EDGE that maps to full
    // output, so a stick that can't physically reach its corners still hits 100%
    // (short-throw / handheld sticks like the AYN Odin). 0 = off. Applied in
    // MainActivityRuntime.shapeStickMag as the upper edge of the post-deadzone re-normalize window.
    // On by default at 10%: a pad held all the way can read as little as 92%, and a game that wants
    // nearly all of it to run (Persona 5, about 98%) then keeps dropping to a walk.
    private const val KEY_STICK_OUTER = "pad.stick.outerDeadzone"
    const val STICK_OUTER_MAX = 0.40f
    private val prefStickOuter = PerStickPref(KEY_STICK_OUTER, 0.10f, 0f, STICK_OUTER_MAX)
    fun stickOuterDeadzone(left: Boolean): Float = prefStickOuter.get(left)
    fun setStickOuterDeadzone(left: Boolean, v: Float) = prefStickOuter.set(left, v)

    // Anti-deadzone (output floor): the SMALLEST non-zero analog output sent to the PS2.
    // Many PS2 games have a large built-in stick deadzone (e.g. Cold Fear / Area 51 ignore
    // the stick until ~45%), so with a linear map the game feels dead at the bottom then
    // jumps. Set this near the game's deadzone and ANY stick movement maps to just past it,
    // so the full physical travel maps smoothly onto the game's active range (immediate +
    // proportional, no jump, no slow zone). 0 = off (unchanged). Applied in MainActivityRuntime.shapeStickMag
    // AFTER sensitivity, only to a non-zero magnitude (true center still reads 0).
    private const val KEY_STICK_ANTIDZ = "pad.stick.antiDeadzone"
    const val STICK_ANTIDZ_MAX = 0.60f
    private val prefStickAntiDz = PerStickPref(KEY_STICK_ANTIDZ, 0.0f, 0f, STICK_ANTIDZ_MAX)

    // Square gate: send the full per-axis range on diagonals instead of capping them to the
    // unit circle. A DualShock 3 is circular-gated, so a full diagonal is ~0.707 per axis, and
    // emitting that is technically faithful -- but it lands inside the internal deadzone of games
    // that test each axis separately, and their camera then crawls diagonally while the cardinals
    // are fine. Oblivion is the case that found this.
    //
    // DEFAULT ON. Faithfulness to a circular gate is not worth a control scheme that feels broken,
    // and a modern pad's own gate is closer to square anyway. Off restores the hardware curve for
    // anyone who wants it. Per stick.
    private const val KEY_STICK_SQUARE = "pad.stick.square"
    fun stickSquareGate(left: Boolean): Boolean =
        MainActivityRuntime.prefs.getBoolean(KEY_STICK_SQUARE + if (left) ".l" else ".r", true)
    fun setStickSquareGate(left: Boolean, v: Boolean) =
        MainActivityRuntime.prefs.edit { putBoolean(KEY_STICK_SQUARE + if (left) ".l" else ".r", v) }

    fun stickAntiDeadzone(left: Boolean): Float = prefStickAntiDz.get(left)
    fun setStickAntiDeadzone(left: Boolean, v: Float) = prefStickAntiDz.set(left, v)

    // ---- Stick shaping, shared by every stick that drives a PS3 analog stick -----------------
    //
    // A physical stick (MainActivityRuntime.accumStickRadial) and the on-screen sticks
    // (TouchControlsOverlay, both the drawn sticks and the full-half invisible ones) go through
    // these same steps, so every Stick Feel setting means the same thing on both. The on-screen
    // sticks used to apply only the deadzone, per axis, to a finger capped to a circle: their
    // diagonals stopped at about 70% on each axis whatever Full Diagonal Range, Sensitivity or
    // Outer Deadzone said, so a game that wants more than that on an axis to run slowed or
    // stopped on diagonals (issue #235), and no setting could reach full speed sooner.

    // Off-axis bleed gate: the minor axis is dropped when it is below this fraction of the major
    // one, so a near-cardinal push on a stick that is not perfectly centred on the other axis does
    // not leak a phantom second direction ("up also presses right"). 0.15 snaps only diagonals
    // shallower than about 9 degrees to the cardinal; genuine diagonals pass through untouched.
    private const val STICK_CROSS_GATE = 0.15f

    /** Deadzone, outer deadzone, curve, sensitivity and anti-deadzone, applied to a stick's radial
     *  magnitude [m] in [0, 1]. Returns the magnitude to send, in [0, 1]. */
    fun shapeStickMagnitude(m: Float, left: Boolean): Float {
        val dz = stickDeadzone(left)
        if (m <= dz) return 0f
        // Re-normalize the window [dz, 1-outer] to [0, 1] so output ramps smoothly
        // from 0 past the inner deadzone (no jump), and reaches FULL at (1-outer) --
        // the outer/anti-deadzone lets a short-throw stick that can't physically
        // reach its corners still hit 100%. Then apply the accel curve + sensitivity.
        // ALL feel tunables are PER-STICK now (left/right independent).
        val outer = stickOuterDeadzone(left)
        val hi = (1f - outer).coerceAtLeast(dz + 0.01f) // upper edge; guard hi > dz
        val t = ((m - dz) / (hi - dz)).coerceIn(0f, 1f)
        // Acceleration + the response-curve preset compose into one exponent (both reshape
        // magnitude; exp==1 = linear = unchanged).
        val exp = 1f + stickAcceleration(left) + stickCurveGamma(left)
        val curved =
            if (exp != 1f) Math.pow(t.toDouble(), exp.toDouble()).toFloat()
            else t
        val out = (curved * stickSensitivity(left)).coerceIn(0f, 1f)
        // Anti-deadzone (output floor): lift ANY non-zero output up to start at the floor,
        // so a game with its own large stick deadzone responds the instant the stick moves
        // and the rest of the travel maps proportionally above it (no dead bottom, no jump).
        // True center (out == 0) stays 0. 0 floor = unchanged behaviour.
        if (out <= 0f) return 0f
        val anti = stickAntiDeadzone(left)
        return if (anti > 0f) (anti + out * (1f - anti)).coerceIn(0f, 1f) else out
    }

    /** One stick's vector ([vx], [vy], each in [-1, 1]) to the deflection to send, written to
     *  [out] as x then y, each in [-1, 1]. The bleed gate chooses the direction, the radial
     *  magnitude is shaped by [shapeStickMagnitude], and with Full Diagonal Range on a diagonal
     *  is expanded to the square, so a full diagonal reaches 1.0 on both axes. */
    fun shapeStickVector(vx: Float, vy: Float, left: Boolean, out: FloatArray) {
        var gx = vx
        var gy = vy
        val ax = kotlin.math.abs(gx)
        val ay = kotlin.math.abs(gy)
        if (ax >= ay) { if (ay < ax * STICK_CROSS_GATE) gy = 0f }
        else { if (ax < ay * STICK_CROSS_GATE) gx = 0f }
        // Magnitude from the RAW vector: the snap only chooses the direction. Measured after it, a
        // near-straight push lost the dropped axis's share and fell short of full tilt.
        val mag = kotlin.math.hypot(vx, vy)
        if (mag <= 0f) { out[0] = 0f; out[1] = 0f; return }
        val shaped = shapeStickMagnitude(mag.coerceAtMost(1f), left)
        // Dividing by the magnitude caps a full diagonal at the unit circle: 0.707 per axis, which
        // is what a circular-gated DualShock 3 really sends. Games that deadzone each axis on its
        // own then ignore diagonals almost entirely. Dividing by the LARGER axis instead expands
        // to the square, so a full diagonal reaches 1.0 on both. Same result on the cardinals.
        val denom = if (stickSquareGate(left)) kotlin.math.max(kotlin.math.abs(gx), kotlin.math.abs(gy))
            else kotlin.math.hypot(gx, gy)
        val scale = if (denom > 0f) shaped / denom else 0f
        out[0] = (gx * scale).coerceIn(-1f, 1f)
        out[1] = (gy * scale).coerceIn(-1f, 1f)
    }

    // Master rumble / vibration enable. Gates NativeApp.onPadRumble (controller motors AND
    // the device-haptic fallback). Persisted in prefs and mirrored into the native gate
    // NativeApp.sRumbleEnabled — live on change and at app start (MainActivityRuntime.onCreate). Default on.
    private const val KEY_RUMBLE = "pad.rumble.enabled"
    fun rumbleEnabled(): Boolean = MainActivityRuntime.prefs.getBoolean(KEY_RUMBLE, true)
    fun setRumbleEnabled(on: Boolean) {
        MainActivityRuntime.prefs.edit { putBoolean(KEY_RUMBLE, on) }
        com.armsx3.NativeApp.sRumbleEnabled = on
    }

    // Whether the PHONE's motor may be used. Rumble prefers a connected controller's motor and
    // falls back to the phone; this gates only that fallback, so playing on a pad need not mean
    // the phone buzzes too. Mirrored into NativeApp.sPhoneRumbleEnabled the same way KEY_RUMBLE
    // is — live on change and at app start. Default on, so a phone-only player is unaffected.
    private const val KEY_RUMBLE_PHONE = "pad.rumble.phone"
    fun phoneRumbleEnabled(): Boolean = MainActivityRuntime.prefs.getBoolean(KEY_RUMBLE_PHONE, true)
    fun setPhoneRumbleEnabled(on: Boolean) {
        MainActivityRuntime.prefs.edit { putBoolean(KEY_RUMBLE_PHONE, on) }
        com.armsx3.NativeApp.sPhoneRumbleEnabled = on
    }

    // Haptic strength: one multiplier scaling ALL vibration — controller rumble AND on-screen
    // touch ticks both funnel through NativeApp.rumbleOne. 0..200 % (100 = as the game/UI
    // authored it), so it tames a too-strong motor or boosts a weak one. Persisted and mirrored
    // into NativeApp.sHapticScale live on change and at app start (MainActivityRuntime).
    private const val KEY_HAPTIC_INTENSITY = "pad.haptic.intensity"
    fun hapticIntensity(): Int = MainActivityRuntime.prefs.getInt(KEY_HAPTIC_INTENSITY, 100)
    fun setHapticIntensity(pct: Int) {
        val clamped = pct.coerceIn(0, 200)
        MainActivityRuntime.prefs.edit { putInt(KEY_HAPTIC_INTENSITY, clamped) }
        com.armsx3.NativeApp.sHapticScale = clamped / 100f
    }
    /** Push the persisted haptic strength into the native gate; call once at app start. */
    fun syncHapticIntensity() {
        com.armsx3.NativeApp.sHapticScale = hapticIntensity() / 100f
    }

    // Multitap is gone: it was a PS2 accessory that split two physical ports into
    // four slots each. The PS3 exposes seven ports natively (CELL_PAD_MAX_PORT_NUM),
    // so there is no switch to offer -- PadRouter always fills all seven.

    // ---- Gyroscope / motion controls (per-game aware) ---------------------
    // Drive a PS2 analog stick from the device's motion sensors: AIM (mode 1) reads the
    // gyroscope's angular velocity onto the RIGHT stick (camera / look), STEERING
    // (mode 2) reads the game-rotation-vector's roll onto the LEFT stick's X (tilt to
    // steer). OFF (default) leaves the sensors untouched. Sensitivity / smoothing /
    // invert tune the feel. These follow the SAME Global/per-game scope as the button
    // binds (#246): a per-game override lives under "game.<serial>." and shadows the
    // global value for that serial only. The sensor lifecycle in TouchControlsOverlay
    // reads the runtime (per-game aware) getters while the game is running.
    const val GYRO_OFF = 0
    const val GYRO_AIM = 1
    const val GYRO_STEER = 2
    private const val KEY_GYRO_MODE = "pad.gyro.mode"
    private const val KEY_GYRO_SENS = "pad.gyro.sensitivity"
    private const val KEY_GYRO_SMOOTH = "pad.gyro.smoothing"
    private const val KEY_GYRO_INVX = "pad.gyro.invertX"
    private const val KEY_GYRO_INVY = "pad.gyro.invertY"
    // Which analog stick Aim mode drives: 0 = Right (default, most FPS), 1 = Left
    // (games that aim with the left stick, e.g. Resident Evil 4). No effect in Steer mode.
    const val GYRO_STICK_RIGHT = 0
    const val GYRO_STICK_LEFT = 1
    private const val KEY_GYRO_AIM_STICK = "pad.gyro.aimStick"
    // Which stick Steer mode drives, same values; Left by default, as it always was (ARMSX2 #592).
    private const val KEY_GYRO_STEER_STICK = "pad.gyro.steerStick"
    // Separate X and Y sensitivity (ARMSX2 #592). Off: one slider sets both, and Steer mode is X
    // only, as it always was. On: each axis has its own 0-300%, where 0 turns that axis off, and
    // Steer mode also reads tipping the device forward and back as Y. The two default to the
    // single slider's value, so switching this on starts from the same feel.
    private const val KEY_GYRO_SPLIT = "pad.gyro.splitAxes"
    private const val KEY_GYRO_SENS_X = "pad.gyro.sensitivityX"
    private const val KEY_GYRO_SENS_Y = "pad.gyro.sensitivityY"

    // Runtime (per-game aware): read by the sensor lifecycle while a game runs.
    fun gyroMode(): Int = resolveInt(KEY_GYRO_MODE, GYRO_OFF).coerceIn(0, 2)
    fun gyroSensitivity(): Int = resolveInt(KEY_GYRO_SENS, 100).coerceIn(25, 300)
    fun gyroSmoothing(): Int = resolveInt(KEY_GYRO_SMOOTH, 45).coerceIn(0, 90)
    fun gyroInvertX(): Boolean = resolveBoolean(KEY_GYRO_INVX, false)
    fun gyroInvertY(): Boolean = resolveBoolean(KEY_GYRO_INVY, false)
    fun gyroAimStick(): Int = resolveInt(KEY_GYRO_AIM_STICK, GYRO_STICK_RIGHT).coerceIn(0, 1)
    fun gyroSteerStick(): Int = resolveInt(KEY_GYRO_STEER_STICK, GYRO_STICK_LEFT).coerceIn(0, 1)
    fun gyroSplitAxes(): Boolean = resolveBoolean(KEY_GYRO_SPLIT, false)
    fun gyroSensitivityX(): Int = resolveInt(KEY_GYRO_SENS_X, gyroSensitivity()).coerceIn(0, 300)
    fun gyroSensitivityY(): Int = resolveInt(KEY_GYRO_SENS_Y, gyroSensitivity()).coerceIn(0, 300)

    // Scope-explicit (Pad UI): read the global tier (serial=null) or a per-game tier.
    fun gyroModeScope(serial: String?): Int = scopedInt(KEY_GYRO_MODE, serial, GYRO_OFF).coerceIn(0, 2)
    fun gyroSensitivityScope(serial: String?): Int = scopedInt(KEY_GYRO_SENS, serial, 100).coerceIn(25, 300)
    fun gyroSmoothingScope(serial: String?): Int = scopedInt(KEY_GYRO_SMOOTH, serial, 45).coerceIn(0, 90)
    fun gyroInvertXScope(serial: String?): Boolean = scopedBoolean(KEY_GYRO_INVX, serial, false)
    fun gyroInvertYScope(serial: String?): Boolean = scopedBoolean(KEY_GYRO_INVY, serial, false)
    fun gyroAimStickScope(serial: String?): Int = scopedInt(KEY_GYRO_AIM_STICK, serial, GYRO_STICK_RIGHT).coerceIn(0, 1)
    fun gyroSteerStickScope(serial: String?): Int = scopedInt(KEY_GYRO_STEER_STICK, serial, GYRO_STICK_LEFT).coerceIn(0, 1)
    fun gyroSplitAxesScope(serial: String?): Boolean = scopedBoolean(KEY_GYRO_SPLIT, serial, false)
    fun gyroSensitivityXScope(serial: String?): Int =
        scopedInt(KEY_GYRO_SENS_X, serial, gyroSensitivityScope(serial)).coerceIn(0, 300)
    fun gyroSensitivityYScope(serial: String?): Int =
        scopedInt(KEY_GYRO_SENS_Y, serial, gyroSensitivityScope(serial)).coerceIn(0, 300)

    fun setGyroMode(value: Int, serial: String? = null) =
        MainActivityRuntime.prefs.edit { putInt(scopedKey(KEY_GYRO_MODE, serial), value) }
    fun setGyroSensitivity(value: Int, serial: String? = null) =
        MainActivityRuntime.prefs.edit { putInt(scopedKey(KEY_GYRO_SENS, serial), value) }
    fun setGyroSmoothing(value: Int, serial: String? = null) =
        MainActivityRuntime.prefs.edit { putInt(scopedKey(KEY_GYRO_SMOOTH, serial), value) }
    fun setGyroInvertX(on: Boolean, serial: String? = null) =
        MainActivityRuntime.prefs.edit { putBoolean(scopedKey(KEY_GYRO_INVX, serial), on) }
    fun setGyroInvertY(on: Boolean, serial: String? = null) =
        MainActivityRuntime.prefs.edit { putBoolean(scopedKey(KEY_GYRO_INVY, serial), on) }
    fun setGyroAimStick(value: Int, serial: String? = null) =
        MainActivityRuntime.prefs.edit { putInt(scopedKey(KEY_GYRO_AIM_STICK, serial), value) }
    fun setGyroSteerStick(value: Int, serial: String? = null) =
        MainActivityRuntime.prefs.edit { putInt(scopedKey(KEY_GYRO_STEER_STICK, serial), value) }
    fun setGyroSplitAxes(on: Boolean, serial: String? = null) =
        MainActivityRuntime.prefs.edit { putBoolean(scopedKey(KEY_GYRO_SPLIT, serial), on) }
    fun setGyroSensitivityX(value: Int, serial: String? = null) =
        MainActivityRuntime.prefs.edit { putInt(scopedKey(KEY_GYRO_SENS_X, serial), value) }
    fun setGyroSensitivityY(value: Int, serial: String? = null) =
        MainActivityRuntime.prefs.edit { putInt(scopedKey(KEY_GYRO_SENS_Y, serial), value) }

    // ---- Custom per-direction stick→button binding (StickMode.CUSTOM) ----

    /** The four directions of a stick, each independently bindable in CUSTOM mode. */
    enum class StickDir(val id: String) { UP("up"), DOWN("down"), LEFT("left"), RIGHT("right") }

    /** A PS2 button a stick direction may map to (digital setPadButton codes from
     *  native-lib.cpp). [label] drives the picker UI. */
    data class PsButton(val code: Int, val label: String)
    val stickTargets = listOf(
        PsButton(19, "D-Pad Up"), PsButton(20, "D-Pad Down"),
        PsButton(21, "D-Pad Left"), PsButton(22, "D-Pad Right"),
        PsButton(96, "Cross"), PsButton(97, "Circle"),
        PsButton(99, "Square"), PsButton(100, "Triangle"),
        PsButton(102, "L1"), PsButton(103, "R1"),
        PsButton(104, "L2"), PsButton(105, "R2"),
        PsButton(106, "L3"), PsButton(107, "R3"),
        PsButton(108, "Start"), PsButton(109, "Select"),
        PsButton(200, "Analog (toggle)"),
    )
    fun stickTargetLabel(code: Int): String =
        hotkeyForStickCode(code)?.let { "Hotkey: ${it.label}" }
            ?: if (code in 110..123) "Analog (default)"
            else stickTargets.firstOrNull { it.code == code }?.label ?: "Code $code"

    // Default per-direction code = the stick's native analog code, so a fresh
    // CUSTOM stick behaves exactly like ANALOG until the user rebinds a direction.
    private fun defaultCustomCode(left: Boolean, dir: StickDir): Int = when {
        left && dir == StickDir.UP -> 110
        left && dir == StickDir.DOWN -> 112
        left && dir == StickDir.LEFT -> 113
        left && dir == StickDir.RIGHT -> 111
        !left && dir == StickDir.UP -> 120
        !left && dir == StickDir.DOWN -> 122
        !left && dir == StickDir.LEFT -> 123
        else -> 121 // right stick, RIGHT
    }
    private fun customKey(left: Boolean, dir: StickDir, player: Int = 0) =
        playerPrefix(player) + "pad.${if (left) "lstick" else "rstick"}.${dir.id}.code"
    // Runtime (per-game aware): used by the stick dispatcher.
    fun customStickCode(left: Boolean, dir: StickDir, player: Int = 0): Int =
        resolveInt(customKey(left, dir, player), defaultCustomCode(left, dir))
    fun setCustomStickCode(left: Boolean, dir: StickDir, code: Int, player: Int = 0, serial: String? = null) =
        MainActivityRuntime.prefs.edit {
            putInt(
                scopedKey(customKey(left, dir, player), serial),
                code
            )
        }
    /** Scope-explicit read for the Pad UI (per-game tier else global baseline). */
    fun customStickCodeScope(left: Boolean, dir: StickDir, player: Int, serial: String?): Int =
        scopedInt(customKey(left, dir, player), serial, defaultCustomCode(left, dir))

    // A CUSTOM stick direction can fire an ARMSX2 hotkey (Quick Save/Load State, etc.)
    // instead of a PS2 button — so a freed-up stick direction (e.g. when the left stick
    // already drives the D-pad) becomes a hotkey trigger. Hotkey targets share the
    // customStickCode storage via a reserved code range (no separate persistence). To
    // bind one, the user — while capturing a direction — presses a physical button they
    // already assigned to that hotkey in the Hotkeys tab; PadTab maps it to these codes.
    // Edge-triggered in MainActivityRuntime.emitCustom (fires once when the direction crosses the
    // digital threshold). [SysHotkey] is defined later in this object — fine, it's an
    // object so member order doesn't matter.
    const val HOTKEY_STICK_CODE_BASE = 300
    fun stickCodeForHotkey(h: SysHotkey): Int = HOTKEY_STICK_CODE_BASE + h.ordinal
    fun hotkeyForStickCode(code: Int): SysHotkey? {
        val i = code - HOTKEY_STICK_CODE_BASE
        return if (i in SysHotkey.values().indices) SysHotkey.values()[i] else null
    }

    /** Active CUSTOM stick-direction capture target, or null. (left, dir). When
     *  non-null the Pad tab is waiting for a physical button to bind to this
     *  direction — same model as [captureHotkey] / the per-Action [padCapturing]
     *  flow. Observed by the row UI for the yellow "Press a button..." text. */
    val captureStickDir = mutableStateOf<Pair<Boolean, StickDir>?>(null)

    /** Bumped after a stick-dir (re)bind so the observing row recomposes. */
    val stickBindTick = mutableStateOf(0)

    /** Resolve a captured physical keycode to the PS2 setPadButton code it drives,
     *  or null if that physical button isn't bound to any pad Action. Same
     *  physical->target lookup the gameplay path uses, e.g. physical-Cross -> 96.
     *  Reusing it means "stick Up = Cross" needs no new table. */
    fun stickCodeForPhysical(physicalKeyCode: Int, player: Int = 0): Int? =
        targetForPhysical(physicalKeyCode, player)

    fun beginStickCapture(left: Boolean, dir: StickDir) { captureStickDir.value = left to dir }
    fun endStickCapture() { captureStickDir.value = null; stickBindTick.value++ }

    /** Clear a direction back to its analog default (the Reset affordance). With a
     *  [serial], clears only that game's per-game override for the direction. */
    fun resetStickCode(left: Boolean, dir: StickDir, player: Int = 0, serial: String? = null) {
        MainActivityRuntime.prefs.edit { remove(scopedKey(customKey(left, dir, player), serial)) }; stickBindTick.value++
    }

    private const val KEY_PREFIX = "pad.map."

    // Runtime (per-game aware): used by targetForPhysical on the input path.
    fun physicalFor(action: Action, player: Int = 0): Int =
        resolveInt(playerPrefix(player) + KEY_PREFIX + action.id, action.defaultPhysicalKeyCode)

    /** Scope-explicit read for the Pad UI: the binding at [serial]'s tier, else
     *  the global baseline. serial=null reads/edits the global tier. */
    fun physicalForScope(action: Action, player: Int, serial: String?): Int =
        scopedInt(playerPrefix(player) + KEY_PREFIX + action.id, serial, action.defaultPhysicalKeyCode)

    // Reserved keycodes for binding an ANALOG STICK DIRECTION to a SysHotkey from the
    // Hotkeys tab (the d-pad already binds via its HAT->key translation; analog sticks
    // didn't). Real Android keycodes top out far below 1000, so this never collides.
    // 8 directions: L then R stick, each in StickDir ordinal order (Up/Down/Left/Right).
    const val STICK_HOTKEY_KEY_BASE = 1000
    fun stickHotkeyKeyCode(left: Boolean, dir: StickDir): Int =
        STICK_HOTKEY_KEY_BASE + (if (left) 0 else 4) + dir.ordinal

    fun labelForKey(keyCode: Int): String = when (keyCode) {
        KeyEvent.KEYCODE_UNKNOWN -> "Not set"
        in STICK_HOTKEY_KEY_BASE until STICK_HOTKEY_KEY_BASE + 8 -> {
            val i = keyCode - STICK_HOTKEY_KEY_BASE
            "${if (i < 4) "L-Stick" else "R-Stick"} ${StickDir.values()[i % 4].id.replaceFirstChar { it.uppercase() }}"
        }
        KeyEvent.KEYCODE_DPAD_UP -> "D-Pad Up"
        KeyEvent.KEYCODE_DPAD_DOWN -> "D-Pad Down"
        KeyEvent.KEYCODE_DPAD_LEFT -> "D-Pad Left"
        KeyEvent.KEYCODE_DPAD_RIGHT -> "D-Pad Right"
        KeyEvent.KEYCODE_BUTTON_A -> "Button A"
        KeyEvent.KEYCODE_BUTTON_B -> "Button B"
        KeyEvent.KEYCODE_BUTTON_X -> "Button X"
        KeyEvent.KEYCODE_BUTTON_Y -> "Button Y"
        KeyEvent.KEYCODE_BUTTON_L1 -> "L1"
        KeyEvent.KEYCODE_BUTTON_R1 -> "R1"
        KeyEvent.KEYCODE_BUTTON_L2 -> "L2"
        KeyEvent.KEYCODE_BUTTON_R2 -> "R2"
        KeyEvent.KEYCODE_BUTTON_THUMBL -> "L3"
        KeyEvent.KEYCODE_BUTTON_THUMBR -> "R3"
        KeyEvent.KEYCODE_BUTTON_SELECT -> "Select"
        KeyEvent.KEYCODE_BUTTON_START -> "Start"
        else -> KeyEvent.keyCodeToString(keyCode).removePrefix("KEYCODE_")
    }

    fun bind(action: Action, physicalKeyCode: Int, player: Int = 0, serial: String? = null) {
        MainActivityRuntime.prefs.edit {
            putInt(
                scopedKey(
                    playerPrefix(player) + KEY_PREFIX + action.id,
                    serial
                ), physicalKeyCode
            )
        }
        invalidateRuntimeCaches()
    }

    /** Unbind a pad button: store KEYCODE_UNKNOWN — the same "unbound" sentinel the
     *  analog-toggle action already uses by default. physicalFor() then returns UNKNOWN
     *  (never matches a real key in targetForPhysical), labelForKey shows "Not set", and
     *  the freed physical button can instead be assigned as an ARMSX2 hotkey. With a
     *  [serial], unbinds the button for that game only (per-game override). */
    fun clearAction(action: Action, player: Int = 0, serial: String? = null) {
        MainActivityRuntime.prefs.edit().putInt(scopedKey(playerPrefix(player) + KEY_PREFIX + action.id, serial), KeyEvent.KEYCODE_UNKNOWN).apply()
        invalidateRuntimeCaches()
    }

    /** Reset button binds for [player]. serial=null clears the GLOBAL binds; a
     *  serial removes that game's per-game button overrides (reverting to global). */
    fun reset(player: Int = 0, serial: String? = null) {
        val edit = MainActivityRuntime.prefs.edit()
        actions.forEach { edit.remove(scopedKey(playerPrefix(player) + KEY_PREFIX + it.id, serial)) }
        edit.apply()
        invalidateRuntimeCaches()
    }

    /** Clear ALL per-game controller overrides for [serial] / [player] — button
     *  binds, stick modes AND custom stick codes — reverting that game fully to
     *  global. Used by the Pad-tab Reset when editing in Game scope. */
    fun clearGameOverrides(serial: String, player: Int) {
        if (serial.isEmpty()) return
        val edit = MainActivityRuntime.prefs.edit()
        actions.forEach { edit.remove(gameKey(serial, playerPrefix(player) + KEY_PREFIX + it.id)) }
        edit.remove(gameKey(serial, playerPrefix(player) + KEY_LSTICK))
            .remove(gameKey(serial, playerPrefix(player) + KEY_RSTICK))
        for (left in booleanArrayOf(true, false))
            for (dir in StickDir.values())
                edit.remove(gameKey(serial, customKey(left, dir, player)))
        edit.apply()
        invalidateRuntimeCaches()
        stickBindTick.value++
    }

    // ---- Named mapping profiles (#186) ------------------------------------
    //
    // "Save my Tomb Raider pad layout and let me pick it again later." A profile is
    // a named snapshot of the MAPPING layer for one player: button binds, stick
    // modes, custom stick codes. That's the same boundary the per-game scope draws
    // (see [clearGameOverrides]) and for the same reason — controller FEEL
    // (deadzone/sensitivity/accel/invert/rumble) describes the physical pad, not a
    // game's control scheme, so it belongs to neither.
    //
    // Snapshots are COMPLETE, not sparse: every key is written with its effective
    // value, defaults included. Applying a profile then fully REPLACES the mapping
    // instead of leaving the previous one showing through the gaps — the same
    // reasoning as the shader parameter push, and the reason "apply" is predictable.
    //
    // Profiles are player-agnostic on disk: a profile captured from P1 applies to
    // whichever player you apply it to, because the stored keys are unprefixed.

    private const val KEY_PAD_PROFILES = "pad.profiles"
    private const val PAD_PROFILE_FILE_SUFFIX = ".pad.json"

    /** Every mapping key for [player], WITHOUT the player prefix — the prefix is
     *  applied on read/write so a profile can move between players. */
    private fun mappingKeys(): List<String> = buildList {
        actions.forEach { add(KEY_PREFIX + it.id) }
        add(KEY_LSTICK)
        add(KEY_RSTICK)
        for (left in booleanArrayOf(true, false))
            for (dir in StickDir.values())
                add("pad.${if (left) "lstick" else "rstick"}.${dir.id}.code")
    }

    /** The mapping [player] currently has at [serial]'s tier, as `key -> value`. */
    fun captureProfile(player: Int, serial: String?): JSONObject {
        val o = JSONObject()
        actions.forEach { o.put(KEY_PREFIX + it.id, physicalForScope(it, player, serial)) }
        o.put(KEY_LSTICK, leftStickModeScope(player, serial).id)
        o.put(KEY_RSTICK, rightStickModeScope(player, serial).id)
        for (left in booleanArrayOf(true, false))
            for (dir in StickDir.values())
                o.put(
                    "pad.${if (left) "lstick" else "rstick"}.${dir.id}.code",
                    customStickCodeScope(left, dir, player, serial),
                )
        return o
    }

    /** Write [values] into [player]'s mapping at [serial]'s tier. Unknown keys are
     *  ignored, so a profile written by a future build with more actions still
     *  applies the parts this build understands. */
    fun applyProfile(values: JSONObject, player: Int, serial: String?) {
        val pfx = playerPrefix(player)
        val edit = MainActivityRuntime.prefs.edit()
        mappingKeys().forEach { base ->
            if (!values.has(base)) return@forEach
            val target = scopedKey(pfx + base, serial)
            when (base) {
                KEY_LSTICK, KEY_RSTICK -> edit.putString(target, values.optString(base))
                else -> edit.putInt(target, values.optInt(base))
            }
        }
        edit.apply()
        invalidateRuntimeCaches()
        stickBindTick.value++
    }

    private fun readProfiles(): JSONObject =
        runCatching { JSONObject(MainActivityRuntime.prefs.getString(KEY_PAD_PROFILES, "{}") ?: "{}") }
            .getOrDefault(JSONObject())

    private fun padFileNameFor(name: String): String =
        ProfileFiles.nameFor(name, PAD_PROFILE_FILE_SUFFIX)

    /** Mirror prefs to `<DataRoot>/inputprofiles/<name>.pad.json`, dropping orphans.
     *  Same portable-folder contract as the touch profiles, different suffix, so the
     *  two kinds coexist in one folder. Best-effort. */
    private fun syncPadProfileFolder() {
        val dir = MainActivityRuntime.inputProfilesDir() ?: return
        runCatching {
            val store = readProfiles()
            val want = HashMap<String, JSONObject>()
            store.keys().forEach { n ->
                store.optJSONObject(n)?.let { v ->
                    want[padFileNameFor(n)] = JSONObject().put("name", n).put("values", v)
                }
            }
            for ((fn, body) in want) File(dir, fn).writeText(body.toString())
            dir.listFiles { f -> f.name.endsWith(PAD_PROFILE_FILE_SUFFIX) }?.forEach { f ->
                // A file that is no profile we can read is not ours to delete.
                if (f.name !in want && runCatching { JSONObject(f.readText()).has("name") }.getOrDefault(false))
                    runCatching { f.delete() }
            }
        }
    }

    /** Pull in folder profiles prefs doesn't have yet, so a hand-dropped file or a
     *  moved data folder shows up. Prefs stays the live source. */
    private fun importPadProfileFolder(store: JSONObject) {
        val dir = MainActivityRuntime.inputProfilesDir() ?: return
        runCatching {
            dir.listFiles { f -> f.name.endsWith(PAD_PROFILE_FILE_SUFFIX) }
                ?.sortedBy { it.name }
                ?.forEach { f ->
                    runCatching {
                        val o = JSONObject(f.readText())
                        val n = o.optString("name")
                        val v = o.optJSONObject("values")
                        if (n.isNotEmpty() && v != null && !store.has(n)) store.put(n, v)
                    }
                }
        }
    }

    /** Bumped on any profile add/delete so the Pad tab's list recomposes. */
    val padProfileTick = mutableStateOf(0)

    /** Saved profile names, prefs + portable folder merged, A→Z. */
    fun listProfiles(): List<String> {
        val store = readProfiles()
        importPadProfileFolder(store)
        return store.keys().asSequence().toList().sortedBy { it.lowercase() }
    }

    /** True when a profile called [name] is already saved, so saving under it would replace it. */
    fun hasProfile(name: String): Boolean = name.trim() in listProfiles()

    /** Snapshot [player]'s mapping at [serial]'s tier under [name], overwriting a
     *  same-named profile. Returns false if the name is blank — the caller reports
     *  that rather than silently doing nothing. */
    fun saveProfile(name: String, player: Int, serial: String?): Boolean {
        val trimmed = name.trim()
        if (trimmed.isEmpty()) return false
        val store = readProfiles()
        importPadProfileFolder(store)
        store.put(trimmed, captureProfile(player, serial))
        MainActivityRuntime.prefs.edit { putString(KEY_PAD_PROFILES, store.toString()) }
        syncPadProfileFolder()
        padProfileTick.value++
        return true
    }

    /** Apply saved profile [name] to [player] at [serial]'s tier. False if it's gone. */
    fun applyProfile(name: String, player: Int, serial: String?): Boolean {
        val store = readProfiles()
        importPadProfileFolder(store)
        val values = store.optJSONObject(name) ?: return false
        applyProfile(values, player, serial)
        return true
    }

    fun deleteProfile(name: String) {
        val store = readProfiles()
        importPadProfileFolder(store)
        store.remove(name)
        MainActivityRuntime.prefs.edit { putString(KEY_PAD_PROFILES, store.toString()) }
        syncPadProfileFolder()
        padProfileTick.value++
    }

    /** True if [serial] has ANY per-game controller override for [player]. Drives
     *  the Pad-tab "Game" scope badge so the user knows a game-specific map exists. */
    fun hasGameOverrides(serial: String?, player: Int): Boolean {
        if (serial.isNullOrEmpty()) return false
        if (actions.any { MainActivityRuntime.prefs.contains(gameKey(serial, playerPrefix(player) + KEY_PREFIX + it.id)) }) return true
        if (MainActivityRuntime.prefs.contains(gameKey(serial, playerPrefix(player) + KEY_LSTICK))) return true
        if (MainActivityRuntime.prefs.contains(gameKey(serial, playerPrefix(player) + KEY_RSTICK))) return true
        for (left in booleanArrayOf(true, false))
            for (dir in StickDir.values())
                if (MainActivityRuntime.prefs.contains(gameKey(serial, customKey(left, dir, player)))) return true
        return false
    }

    // resetTunables() lived here. It hand-listed the tunable keys, fell behind every setting
    // added after it, and had ZERO call sites — so the "reset controls to defaults" it claimed
    // to serve never existed. Superseded by [resetAllControls], which sweeps by key prefix and
    // therefore cannot drift. Don't reintroduce an enumerated variant.

    fun targetForPhysical(physicalKeyCode: Int, player: Int = 0): Int? {
        // Unbound actions store KEYCODE_UNKNOWN; never let a stray UNKNOWN event match
        // one (it would otherwise map to the first unbound action's PS2 button).
        if (physicalKeyCode == KeyEvent.KEYCODE_UNKNOWN) return null
        return runtimeBindings().targets[tierFor(player)][physicalKeyCode]
    }

    // ---- Turbo / rapid-fire (per PS2 button, per player) -------------------
    // A turbo-flagged button, while its bound PHYSICAL controller button is held,
    // auto-presses/releases the PS2 button at ~15 Hz (MainActivityRuntime.handleTurbo). Global
    // (not per-game). Only the physical-controller dispatch consults this — the
    // on-screen touch buttons stay normal — matching "hold a back paddle to spam".
    private const val TURBO_PREFIX = "pad.turbo."
    private fun turboKey(action: Action, player: Int) = playerPrefix(player) + TURBO_PREFIX + action.id
    fun isTurboAction(action: Action, player: Int = 0): Boolean =
        MainActivityRuntime.prefs.getBoolean(turboKey(action, player), false)
    fun setTurboAction(action: Action, player: Int, on: Boolean) {
        MainActivityRuntime.prefs.edit { putBoolean(turboKey(action, player), on) }
        // Marking a button asks for Turbo, so it must not stay switched off by the hotkey.
        if (on) turboEnabled = true
        invalidateRuntimeCaches()
    }

    /** The Turbo Buttons (toggle) hotkey's switch over all the marked buttons. On again when the
     *  app is reopened, so a marked button never looks set and dead later on. */
    @Volatile
    var turboEnabled = true

    /** True when at least one button of any player is marked for Turbo. */
    fun hasTurboButtons(): Boolean = runtimeBindings().turboTargets.any { it.isNotEmpty() }

    /** True when a physical button's PS2 target [targetKeyCode] is turbo-flagged and Turbo is on. */
    fun isTurboTarget(targetKeyCode: Int, player: Int = 0): Boolean {
        return targetKeyCode in runtimeBindings().turboTargets[tierFor(player)] && turboEnabled
    }

    // ---- System hotkeys (menu / quick save / quick load) -----------------
    // Physical buttons bound to app actions, NOT forwarded to the PS2. Handled in
    // MainActivityRuntime.dispatchKeyEvent (so they can catch KEYCODE_BACK / back-paddle keys the
    // back dispatcher would otherwise swallow). KEYCODE_UNKNOWN = unbound.
    /** [supported] false = the action exists only so the enum's ORDINALS do not move.
     *  Bindings are persisted by ordinal (see hotkeyForStickCode), so deleting a constant
     *  silently re-points every existing binding onto its neighbour. Unsupported entries are
     *  filtered out of the binding UI instead, and their handlers do nothing. */
    enum class SysHotkey(
        val prefKey: String,
        private val englishLabel: String,
        val supported: Boolean = true,
        private val labelKey: String? = null,
    ) {
        MENU("pad.menu.keycode", "Menu / Pause"),
        SAVE_STATE("pad.savestate.keycode", "Quick Save State"),
        LOAD_STATE("pad.loadstate.keycode", "Quick Load State"),
        CYCLE_SLOT("pad.cycleslot.keycode", "Cycle Save Slot"),
        // TEXTURE_DUMP removed: dumping GS textures by hash is a PCSX2 feature.
        // Bindable screenshot, so it can live on a spare button (L3 is the usual pick) instead of
        // the Android system gesture, which interrupts play. Writes a PNG to the snapshots folder.
        SCREENSHOT("pad.screenshot.keycode", "Screenshot"),
        // Toggles the whole on-screen performance overlay (FPS/CPU/GPU/etc.) via
        // the same path as the on-screen OSD button, so the two stay in sync.
        TOGGLE_OSD("pad.toggleosd.keycode", "Cycle Perf Stats (OSD)"),
        // Speed control is PCSX2's: NativeApp.speedhackLimitermode is an Unsupported shim on
        // this core, so these three never did anything but latch a flag and toast about it.
        // Kept as constants purely to hold their ordinals; hidden from the binding UI.
        FAST_FORWARD("pad.fastforward.keycode", "Fast Forward (hold)", supported = false),
        FAST_FORWARD_TOGGLE("pad.fastforwardtoggle.keycode", "Fast Forward (toggle)", supported = false),
        // Slow motion toggle (50% speed, native LimiterModeType::Slomo). DISABLED
        // while RetroAchievements hardcore is active — slowdown is a banned
        // advantage in hardcore, matching desktop PCSX2 (the handler shows an OSD
        // notice instead of engaging).
        SLOW_DOWN("pad.slowdown.keycode", "Slow Down (toggle)", supported = false),
        RES_UP("pad.resup.keycode", "Increase Resolution"),
        RES_DOWN("pad.resdown.keycode", "Decrease Resolution"),
        // ACHIEVEMENTS removed: RetroAchievements has no PS3 support.
        CLOSE_GAME("pad.closegame.keycode", "Close Game"),
        QUIT_APP("pad.quitapp.keycode", "Close Game & Quit"),
        SAVE_AND_EXIT("pad.saveandexit.keycode", "Save State & Exit"),
        RESET_GAME("pad.resetgame.keycode", "Reset Game"),
        // Hold-type binding: while the bound button is held, pressure-capable PS2
        // buttons report a soft (~50%) press. Handled as a HOLD in
        // MainActivityRuntime.dispatchKeyEvent (sets TouchControls.pressureModifierHeld), not as a
        // one-shot action like the others.
        PRESSURE_MOD("pad.pressuremod.keycode", "Pressure Modifier (hold)"),
        // Gyro on/off (issue #337) — bind any spare button so gyro can be silenced
        // mid-game without opening settings. TOGGLE flips it and stays; HOLD is the
        // "only while aiming" binding (gyro live only while the button is held, so the
        // phone can sit still the rest of the time). Both drive
        // MainActivityRuntime.gyroActive and are session-only, never persisted.
        GYRO_TOGGLE("pad.gyrotoggle.keycode", "Gyro On/Off (toggle)"),
        GYRO_HOLD("pad.gyrohold.keycode", "Gyro (hold to aim)"),
        // Raises/drops the Android IME over the running game and routes what it types to the
        // emulated USB keyboard (com.armsx2.input.SoftKeyboard). A hotkey rather than a setting
        // because the point is to type WITHOUT pausing — anything reachable only from the menu
        // would mean pausing to open chat. Only meaningful with Emulate USB Keyboard on.
        // Appended last on purpose: hotkeys are persisted by ordinal (hotkeyForStickCode's
        // index lookup), so inserting mid-enum would re-point everyone's existing bindings.
        TOGGLE_KEYBOARD("pad.togglekeyboard.keycode", "On-Screen Keyboard (toggle)"),
        // Re-zeroes the motion neutral to however the device is being held right now. Matters
        // most on the accelerometer fallback (no gyroscope), where the stick value IS an
        // absolute tilt angle, so "level" has to be defined by the player rather than measured.
        // Also useful for rotation-vector steering after shifting position mid-race.
        // Appended last for the same persisted-by-ordinal reason as TOGGLE_KEYBOARD above.
        GYRO_RECENTER("pad.gyrorecenter.keycode", "Motion Recenter"),
        // The pressure modifier as a toggle (ARMSX2 #304): press once for soft presses, again for
        // full. The hold binding needs a finger on its button for the whole gesture, and a
        // handheld with no spare button has nothing to give it; bound to a two-button combo, this
        // one costs no button at all. Appended last for the persisted-by-ordinal reason above.
        PRESSURE_MOD_TOGGLE("pad.pressuremodtoggle.keycode", "Pressure Modifier (toggle)"),
        // Turns Turbo off and on for every button marked with it, without opening Button Mapping.
        // The marks themselves are kept. Appended last for the persisted-by-ordinal reason above.
        TURBO_TOGGLE("pad.turbotoggle.keycode", "Turbo Buttons (toggle)", labelKey = "hotkeys.turbo.label"),
        // Close Game and Close Game & Quit without their question, for players who want to leave at
        // once. The two above keep asking: a stray press of a button bound to one would lose unsaved
        // progress. Appended last for the persisted-by-ordinal reason above.
        CLOSE_GAME_NOW("pad.closegamenow.keycode", "Close Game (no confirm)", labelKey = "hotkeys.closeNow.label"),
        QUIT_APP_NOW("pad.quitappnow.keycode", "Close Game & Quit (no confirm)", labelKey = "hotkeys.quitNow.label"),
        ;

        val label: String get() = labelKey?.let { com.armsx2.i18n.I18n.get(it) } ?: englishLabel
    }

    /**
     * The hotkeys in the order the screens list them. The enum's order is persisted (ordinals,
     * append only), so a later addition lands at the end even when it belongs beside an older
     * one: the Pressure Modifier toggle beside the hold binding, each no-confirm close beside the
     * close that asks.
     */
    val hotkeysInDisplayOrder: List<SysHotkey> by lazy {
        val placed = listOf(
            SysHotkey.PRESSURE_MOD to SysHotkey.PRESSURE_MOD_TOGGLE,
            SysHotkey.CLOSE_GAME to SysHotkey.CLOSE_GAME_NOW,
            SysHotkey.QUIT_APP to SysHotkey.QUIT_APP_NOW,
        )
        val out = SysHotkey.entries.filter { hk -> placed.none { it.second == hk } }.toMutableList()
        for ((after, hk) in placed) out.add(out.indexOf(after) + 1, hk)
        out
    }

    // A hotkey is either a single button or a two-button combo. The main key is
    // stored under prefKey; an optional modifier (held while the main key is
    // pressed) under prefKey + MOD_SUFFIX. UNKNOWN modifier = single-button.
    private const val MOD_SUFFIX = ".mod"

    private data class RuntimeHotkey(
        val action: SysHotkey,
        val keyCode: Int,
        val modifierCode: Int,
    )

    /**
     * Immutable snapshot used by the gameplay input path. Building it may read
     * SharedPreferences, but key/motion events only perform map/set lookups.
     *
     * One tier per PS3 port. This used to hold two and fold ports 3-7 onto P1, which was
     * the PS2 lineage showing through -- there, slots 2-7 only existed behind a multitap
     * and shared P1's config. The PS3 has seven real ports, the remap UI offers all seven
     * (ControllerManagerScreen / PadTab both iterate 0 until MAX_PADS) and playerPrefix
     * already writes p3..p7, so a bind made for player 4 saved correctly and was then
     * never read back.
     */
    private data class RuntimeBindings(
        val serial: String?,
        val targets: Array<Map<Int, Int>>,
        val turboTargets: Array<Set<Int>>,
        val hotkeys: List<RuntimeHotkey>,
        val dpadAsLeftStick: Boolean,
    )

    @Volatile private var runtimeBindingsCache: RuntimeBindings? = null
    private var runtimeCacheListener: SharedPreferences.OnSharedPreferenceChangeListener? = null

    private fun buildRuntimeBindings(serial: String?): RuntimeBindings {
        val targets = Array(PadRouter.MAX_PADS) { player ->
            buildMap {
                // Preserve actions.firstOrNull semantics when duplicate physical
                // bindings exist: the first action in display order wins.
                actions.forEach { action ->
                    val physical = physicalFor(action, player)
                    if (physical != KeyEvent.KEYCODE_UNKNOWN && !containsKey(physical))
                        put(physical, action.targetKeyCode)
                }
            }
        }
        val turboTargets = Array(PadRouter.MAX_PADS) { player ->
            actions.asSequence()
                .filter { isTurboAction(it, player) }
                .map { it.targetKeyCode }
                .toSet()
        }
        val hotkeys = SysHotkey.values().map { action ->
            RuntimeHotkey(action, hotkeyCode(action), hotkeyModCode(action))
        }
        return RuntimeBindings(
            serial,
            targets,
            turboTargets,
            hotkeys,
            resolveBoolean(KEY_DPAD_AS_LSTICK, false),
        )
    }

    private fun runtimeBindings(): RuntimeBindings {
        val serial = runtimeSerial()
        runtimeBindingsCache?.takeIf { it.serial == serial }?.let { return it }
        return synchronized(this) {
            runtimeBindingsCache?.takeIf { it.serial == serial }
                ?: buildRuntimeBindings(serial).also { runtimeBindingsCache = it }
        }
    }

    /** Controls were written to the preferences by something else (an import): read them again. */
    fun onStoredElsewhere() {
        for (p in listOf(prefStickSens, prefStickAccel, prefStickCurve, prefStickDz, prefStickOuter, prefStickAntiDz)) p.forget()
        invalidateRuntimeCaches()
    }

    fun invalidateRuntimeCaches() {
        runtimeBindingsCache = null
    }

    /** Build the snapshot before gameplay so the first button press does no preference I/O. */
    fun warmRuntimeCaches() {
        runtimeBindings()
        com.armsx2.ui.touch.TouchControls.warmRuntimeMacroCache()
    }

    /** Player tier prefix on a pref key: "p2." through "p7." (P1 carries no prefix). */
    private val PLAYER_TIER = Regex("^p[0-9]+\\.")

    /**
     * True for any pad-mapping pref key, in any scope and any player tier.
     *
     * Keys are shaped "[game.<serial>.][p<N>.]pad.<kind>...", so both optional prefixes come
     * off before the check. Written as a strip rather than the alternation it replaces,
     * because that alternation named p2 and nothing else: a bind made for players 3-7
     * updated prefs without ever invalidating the runtime cache, so it did not take effect
     * until the next launch. Serials carry no dot, which is what makes the scope strip safe.
     */
    private fun isPadMappingKey(key: String): Boolean {
        var rest = key
        if (rest.startsWith("game.")) rest = rest.substringAfter('.').substringAfter('.')
        rest = PLAYER_TIER.replace(rest, "")
        return rest.startsWith("pad.map.") || rest.startsWith("pad.turbo.") ||
            rest == KEY_DPAD_AS_LSTICK
    }

    /**
     * Register once after MainActivityRuntime.prefs is initialized. Only binding
     * keys invalidate the snapshot, so unrelated preferences such as play-time
     * counters do not force rebuilds during gameplay.
     */
    fun installRuntimeCacheInvalidation() {
        if (runtimeCacheListener != null) return
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            val changedKey = key ?: ""
            val padMappingChanged = isPadMappingKey(changedKey)
            val hotkeyChanged = SysHotkey.values().any {
                changedKey == it.prefKey || changedKey == it.prefKey + MOD_SUFFIX
            }
            if (padMappingChanged || hotkeyChanged) invalidateRuntimeCaches()
            if (changedKey.startsWith("touch.macro."))
                com.armsx2.ui.touch.TouchControls.invalidateRuntimeMacroCache()
        }
        runtimeCacheListener = listener
        MainActivityRuntime.prefs.registerOnSharedPreferenceChangeListener(listener)
    }

    fun hotkeyCode(h: SysHotkey): Int =
        MainActivityRuntime.prefs.getInt(h.prefKey, KeyEvent.KEYCODE_UNKNOWN)

    /** Modifier button that must be held with [hotkeyCode], or UNKNOWN for none. */
    fun hotkeyModCode(h: SysHotkey): Int =
        MainActivityRuntime.prefs.getInt(h.prefKey + MOD_SUFFIX, KeyEvent.KEYCODE_UNKNOWN)

    /** Bind a single-button hotkey (clears any modifier). */
    fun bindHotkey(h: SysHotkey, physicalKeyCode: Int) {
        MainActivityRuntime.prefs.edit {
            putInt(h.prefKey, physicalKeyCode)
                .putInt(h.prefKey + MOD_SUFFIX, KeyEvent.KEYCODE_UNKNOWN)
        }
        invalidateRuntimeCaches()
    }

    /** Bind a two-button combo: [modCode] held + [keyCode] pressed. */
    fun bindHotkeyCombo(h: SysHotkey, modCode: Int, keyCode: Int) {
        MainActivityRuntime.prefs.edit {
            putInt(h.prefKey, keyCode)
                .putInt(h.prefKey + MOD_SUFFIX, modCode)
        }
        invalidateRuntimeCaches()
    }

    fun clearHotkey(h: SysHotkey) {
        MainActivityRuntime.prefs.edit {
            putInt(h.prefKey, KeyEvent.KEYCODE_UNKNOWN)
                .putInt(h.prefKey + MOD_SUFFIX, KeyEvent.KEYCODE_UNKNOWN)
        }
        invalidateRuntimeCaches()
    }

    /** Clear ALL system hotkey bindings (the global "Reset to defaults"). Bumps
     *  hotkeyBindTick so the Hotkeys tab recomposes. */
    fun clearAllHotkeys() {
        MainActivityRuntime.prefs.edit {
            SysHotkey.values().forEach {
                putInt(it.prefKey, KeyEvent.KEYCODE_UNKNOWN)
                    .putInt(it.prefKey + MOD_SUFFIX, KeyEvent.KEYCODE_UNKNOWN)
            }
        }
        invalidateRuntimeCaches()
        hotkeyBindTick.value++
    }

    /**
     * Reset the ENTIRE Controls tier — binds for both players, stick modes and custom stick
     * codes, stick feel, gyro, rumble/haptics, multitap and hotkeys.
     *
     * Prefix sweep rather than an enumerated key list on purpose. Every control pref is either
     * `pad.*` (global) or `game.<serial>.*` (per-game, written only by [gameKey]), and an
     * enumerated list silently rots: the previous attempt at this, [resetTunables], listed keys
     * by hand, drifted behind the settings that were added after it, and in the end had NO call
     * site at all — so "reset controls" did nothing. A prefix can't fall behind.
     *
     * @param serial per-game scope: drops that game's overrides so it falls back to global.
     *  Null/blank resets the global tier.
     *
     * Saved mapping PROFILES survive — those are user-authored content, not a setting, and
     * wiping them on a reset would destroy work with no way back.
     */
    fun resetAllControls(serial: String?) {
        val prefs = MainActivityRuntime.prefs
        val keys = prefs.all.keys.toList()
        val doomed = if (!serial.isNullOrEmpty()) {
            val prefix = "game.$serial."
            keys.filter { it.startsWith(prefix) }
        } else {
            keys.filter { it.startsWith("pad.") && it != KEY_PAD_PROFILES }
        }
        prefs.edit {
            doomed.forEach { remove(it) }
            // Hotkeys read "absent" as their DEFAULT binding, not as unbound, so removing the key
            // is not the same as clearing it — write UNKNOWN explicitly. Global scope only;
            // hotkeys have no per-game tier.
            if (serial.isNullOrEmpty()) {
                SysHotkey.values().forEach {
                    putInt(it.prefKey, KeyEvent.KEYCODE_UNKNOWN)
                        .putInt(it.prefKey + MOD_SUFFIX, KeyEvent.KEYCODE_UNKNOWN)
                }
            }
        }
        invalidateRuntimeCaches()
        stickBindTick.value++
        hotkeyBindTick.value++
    }

    /** Human-readable binding, e.g. "Select + R1" or "L1", or "" if unbound. */
    fun hotkeyLabel(h: SysHotkey): String {
        val key = hotkeyCode(h)
        if (key == KeyEvent.KEYCODE_UNKNOWN) return ""
        val mod = hotkeyModCode(h)
        return if (mod == KeyEvent.KEYCODE_UNKNOWN) labelForKey(key)
        else "${labelForKey(mod)} + ${labelForKey(key)}"
    }

    /** Single-button match (combos excluded). Used by the frontend MENU shortcut. */
    fun hotkeyFor(physicalKeyCode: Int): SysHotkey? {
        if (physicalKeyCode == KeyEvent.KEYCODE_UNKNOWN) return null
        return runtimeBindings().hotkeys.firstOrNull {
            it.keyCode == physicalKeyCode && it.modifierCode == KeyEvent.KEYCODE_UNKNOWN
        }?.action
    }

    /** Combo-aware match for the just-pressed [keyCode] given the set of
     *  currently-held physical keys. Combos (modifier held) win over a plain
     *  single binding on the same key, so e.g. Select+R1 fires its action
     *  instead of a bare-R1 binding while Select is held. */
    fun matchHotkey(keyCode: Int, heldKeys: Set<Int>): SysHotkey? {
        if (keyCode == KeyEvent.KEYCODE_UNKNOWN) return null
        val bindings = runtimeBindings().hotkeys
        bindings.firstOrNull {
            it.keyCode == keyCode &&
                it.modifierCode != KeyEvent.KEYCODE_UNKNOWN &&
                heldKeys.contains(it.modifierCode)
        }?.let { return it.action }
        return bindings.firstOrNull {
            it.keyCode == keyCode && it.modifierCode == KeyEvent.KEYCODE_UNKNOWN
        }?.action
    }

    /** True when [keyCode] participates in any hotkey as its main or modifier key. */
    fun isHotkeyKeyOrModifier(keyCode: Int): Boolean =
        keyCode != KeyEvent.KEYCODE_UNKNOWN &&
            runtimeBindings().hotkeys.any {
                it.keyCode == keyCode || it.modifierCode == keyCode
            }

    fun matchesSingleHotkey(action: SysHotkey, keyCode: Int): Boolean =
        runtimeBindings().hotkeys.any {
            it.action == action &&
                it.keyCode == keyCode &&
                it.modifierCode == KeyEvent.KEYCODE_UNKNOWN
        }

    // True while the Pad tab is waiting for a button to bind. MainActivityRuntime.dispatchKeyEvent
    // checks this and lets EVERY key fall through to Compose's onPreviewKeyEvent so
    // any button — including B/A/Y/D-pad/L1/R1 the overlay nav would otherwise
    // consume (B = exit) — can be captured. Normal nav resumes when it clears.
    val padCapturing = mutableStateOf(false)

    /** A pad-button capture in progress from the Controls screen (ControllerManagerScreen). While
     *  set, MainActivityRuntime.dispatchKeyEvent binds the next pressed keycode via this lambda —
     *  handled there, like [captureHotkey], instead of a focus-stealing AlertDialog whose separate
     *  window swallowed controller keys before Compose's onPreviewKeyEvent could see them (the
     *  2.6.0 "can't remap buttons" bug). The lambda binds the key and returns true. */
    val capturePadAction = mutableStateOf<((Int) -> Boolean)?>(null)

    // Capture bridge: the Hotkeys tab calls [beginHotkeyCapture]; the next
    // button(s) seen by MainActivityRuntime.dispatchKeyEvent are bound to it. Press one button
    // for a single bind, or two together for a combo. Observed for UI feedback.
    val captureHotkey = mutableStateOf<SysHotkey?>(null)

    /** Ordered buffer of buttons pressed during an active capture (≤2 used). */
    val captureKeys = mutableListOf<Int>()

    /**
     * eventTime (uptimeMillis) of the first DOWN in the current capture. Used to
     * reject a 2nd keycode that arrives near-simultaneously — some controllers
     * emit two keycodes for one physical press, which would otherwise be misread
     * as a 2-button combo and make single-button hotkeys impossible to bind.
     */
    var captureFirstDownMs = 0L

    /** Start capturing a (re)binding for [h]. */
    fun beginHotkeyCapture(h: SysHotkey) {
        captureKeys.clear()
        captureHotkey.value = h
    }

    /** End the current capture session. */
    fun endHotkeyCapture() {
        captureKeys.clear()
        captureHotkey.value = null
        hotkeyBindTick.value++
    }

    /** Stop waiting for a button with nothing bound: the screen that asked for it is gone. */
    fun cancelHotkeyCapture() {
        if (captureHotkey.value != null) endHotkeyCapture()
    }

    /** Bumped after a (re)bind so observing UI recomposes. */
    val hotkeyBindTick = mutableStateOf(0)
}
