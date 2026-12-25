package com.armsx2.input

import android.os.Handler
import android.os.Looper
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf

/**
 * What one controller is doing right now, for Controller Preview: the normal screens' and XMB mode's.
 *
 * While a preview is open MainActivityRuntime hands every pad event here first, already put into the
 * standard layout, and nothing else gets it: every button can be tried without moving a menu or
 * setting off a hotkey. With several controllers connected it is the one used last. Holding Circle for two seconds leaves the preview, and Back always does.
 *
 * The idea of a live controller preview is Joao Maio's (ARMSX2 PR #1099).
 */
object PadPreview {
    /** How long Circle is held to leave. */
    private const val LEAVE_HOLD_MS = 2_000L

    /** Travel below this is a trigger at rest, as it is in a game. */
    private const val TRIGGER_REST = 0.06f

    private val DPAD = setOf(
        KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN,
        KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT,
    )

    val deviceName = mutableStateOf<String?>(null)

    /** The player the controller is (0 for the first), or -1 before it has been given one. */
    val player = mutableIntStateOf(-1)
    val leftX = mutableFloatStateOf(0f)
    val leftY = mutableFloatStateOf(0f)
    val rightX = mutableFloatStateOf(0f)
    val rightY = mutableFloatStateOf(0f)

    /** Trigger travel, 0 to 1, or -1 on a controller whose triggers are plain buttons. */
    val leftTrigger = mutableFloatStateOf(-1f)
    val rightTrigger = mutableFloatStateOf(-1f)

    private val held = mutableStateMapOf<Int, Boolean>()
    private val hatX = mutableIntStateOf(0)
    private val hatY = mutableIntStateOf(0)

    private var deviceId = Int.MIN_VALUE

    /** Set by the preview on screen: how to leave it. Null when none is open. */
    private var onLeave: (() -> Unit)? = null

    /** The key whose hold left the preview: kept from the menus until it is let go. */
    private var swallowed = KeyEvent.KEYCODE_UNKNOWN
    private var leavingKey = KeyEvent.KEYCODE_UNKNOWN
    private val main by lazy { Handler(Looper.getMainLooper()) }
    private val leave = Runnable {
        swallowed = leavingKey
        onLeave?.invoke()
    }

    val active: Boolean get() = onLeave != null

    fun open(leave: () -> Unit) {
        clear()
        deviceName.value = null
        player.intValue = -1
        deviceId = Int.MIN_VALUE
        onLeave = leave
        PadRouter.connectedPads().firstOrNull()?.let { show(it.deviceId, it.name) }
    }

    /** [leave] is the one [open] was given: a preview already replaced by another closes nothing. */
    fun close(leave: () -> Unit) {
        if (onLeave !== leave) return
        onLeave = null
        clear()
    }

    /** The controller shown was unplugged or fell asleep: nothing on it is held any more. */
    fun onRemoved(id: Int) {
        if (!active || id != deviceId) return
        clear()
        deviceId = Int.MIN_VALUE
        deviceName.value = null
        player.intValue = -1
    }

    private fun clear() {
        main.removeCallbacks(leave)
        held.clear()
        hatX.intValue = 0
        hatY.intValue = 0
        leftX.floatValue = 0f
        leftY.floatValue = 0f
        rightX.floatValue = 0f
        rightY.floatValue = 0f
        leftTrigger.floatValue = -1f
        rightTrigger.floatValue = -1f
    }

    private fun show(id: Int, name: String? = null) {
        if (id == deviceId) return
        clear()
        deviceId = id
        deviceName.value = name ?: runCatching { InputDevice.getDevice(id)?.name }.getOrNull() ?: "Controller"
        player.intValue = PadRouter.claimedPort(id)
    }

    private fun mapping() = player.intValue.coerceAtLeast(0)

    /** True when the preview used the key, and no one else may. */
    fun onKey(event: KeyEvent, keyCode: Int): Boolean {
        if (swallowed != KeyEvent.KEYCODE_UNKNOWN && keyCode == swallowed) {
            if (event.action == KeyEvent.ACTION_UP) {
                swallowed = KeyEvent.KEYCODE_UNKNOWN
                return true
            }
            if (event.repeatCount > 0) return true
            swallowed = KeyEvent.KEYCODE_UNKNOWN
        }
        val leaveNow = onLeave ?: return false
        if (keyCode == KeyEvent.KEYCODE_BACK) {
            if (event.action == KeyEvent.ACTION_UP) leaveNow()
            return true
        }
        if (!isPadKey(event, keyCode)) return false
        if (event.action != KeyEvent.ACTION_DOWN && event.deviceId != deviceId) return true
        show(event.deviceId)
        when (event.action) {
            KeyEvent.ACTION_DOWN -> if (held.put(keyCode, true) == null && leaves(keyCode)) {
                leavingKey = keyCode
                main.removeCallbacks(leave)
                main.postDelayed(leave, LEAVE_HOLD_MS)
            }
            KeyEvent.ACTION_UP -> {
                held.remove(keyCode)
                if (keyCode == leavingKey) main.removeCallbacks(leave)
            }
        }
        return true
    }

    /**
     * [rightXAxis] and the rest are the axes games read on this controller (MainActivityRuntime).
     * Another controller than the one shown takes its place only when [deliberate]: a stick that
     * drifts on a second pad would otherwise keep taking the picture from the one being tried.
     */
    fun onMotion(ev: MotionEvent, deliberate: Boolean, rightXAxis: Int, rightYAxis: Int, leftTravel: Float, rightTravel: Float) {
        if (ev.deviceId != deviceId && deviceName.value != null && !deliberate) return
        show(ev.deviceId)
        leftX.floatValue = ev.getAxisValue(MotionEvent.AXIS_X)
        leftY.floatValue = ev.getAxisValue(MotionEvent.AXIS_Y)
        rightX.floatValue = ev.getAxisValue(rightXAxis)
        rightY.floatValue = ev.getAxisValue(rightYAxis)
        hatX.intValue = direction(ev.getAxisValue(MotionEvent.AXIS_HAT_X))
        hatY.intValue = direction(ev.getAxisValue(MotionEvent.AXIS_HAT_Y))
        leftTrigger.floatValue = leftTravel
        rightTrigger.floatValue = rightTravel
    }

    /** What is pressed, as a game gets it: every held button through its player's button mapping. */
    fun pressedTargets(): Set<Int> = targets(
        held = held.keys.toSet(),
        hatX = hatX.intValue,
        hatY = hatY.intValue,
        leftTravel = leftTrigger.floatValue,
        rightTravel = rightTrigger.floatValue,
    ) { ControllerMappings.targetForPhysical(it, mapping()) }

    /** [pressedTargets] on its own, with the button mapping passed in as [targetOf]. */
    internal fun targets(
        held: Set<Int>,
        hatX: Int,
        hatY: Int,
        leftTravel: Float,
        rightTravel: Float,
        targetOf: (Int) -> Int?,
    ): Set<Int> {
        val physical = HashSet(held)
        if (hatY < 0) physical += KeyEvent.KEYCODE_DPAD_UP
        if (hatY > 0) physical += KeyEvent.KEYCODE_DPAD_DOWN
        if (hatX < 0) physical += KeyEvent.KEYCODE_DPAD_LEFT
        if (hatX > 0) physical += KeyEvent.KEYCODE_DPAD_RIGHT
        if (leftTravel > TRIGGER_REST) physical += KeyEvent.KEYCODE_BUTTON_L2
        if (rightTravel > TRIGGER_REST) physical += KeyEvent.KEYCODE_BUTTON_R2
        return physical.mapNotNullTo(HashSet(), targetOf)
    }

    /** Circle, by its place on the controller or by what it is mapped to (a Joy-Con has no B key). */
    private fun leaves(keyCode: Int) = keyCode == KeyEvent.KEYCODE_BUTTON_B ||
        ControllerMappings.targetForPhysical(keyCode, mapping()) == KeyEvent.KEYCODE_BUTTON_B

    /** A pad's button. The volume keys, a keyboard and the rest of the system's keys stay theirs. */
    private fun isPadKey(event: KeyEvent, keyCode: Int): Boolean =
        KeyEvent.isGamepadButton(keyCode) ||
            // A Joy-Con's buttons, which Android has no key codes for (MainActivityRuntime.effectiveKeyCode).
            keyCode >= 0x10000 ||
            (keyCode in DPAD && (event.isFromSource(InputDevice.SOURCE_GAMEPAD) || event.isFromSource(InputDevice.SOURCE_JOYSTICK)))

    private fun direction(hat: Float) = if (hat < -0.5f) -1 else if (hat > 0.5f) 1 else 0
}
