package com.armsx2.input

import android.view.InputDevice

/**
 * Auto-assigns physical controllers to PS3 pad ports for local multiplayer.
 *
 * The first distinct gamepad to send an event claims port 0, the next claims port 1, and
 * so on up to [MAX_PADS]. Nothing has to be armed first: the PS3 has seven real ports and
 * no multitap accessory, so a pad that joins simply takes the next free one.
 *
 * (This used to model the PS2's layout — two ports, each optionally split into four
 * multitap slots, with slots 2-7 armed natively at boot. None of that applies here.)
 *
 * The on-screen touch controls and all menu navigation always use port 0 — they never go
 * through here. Reset on VM start AND stop ([reset]) so each session re-pairs
 * deterministically.
 *
 * Called only from the in-game input dispatch where a real `event.deviceId` is live.
 */
object PadRouter {
    /**
     * One half of a Joy-Con pair: the left, the right, or either in the charging grip. The pair is
     * one controller to the player but two InputDevices to Android, so both halves share a port.
     * Nintendo's other controllers, and pads in Switch mode that report themselves as one, are whole
     * controllers and take a port each. That the product id tells them apart was found by
     * Joao Zanutto (ARMSX2 PR #1195).
     */
    fun isJoyConHalf(vendorId: Int, productId: Int): Boolean =
        vendorId == 0x057E && (productId == 0x2006 || productId == 0x2007 || productId == 0x200E)

    // Unified slot -> claimed Android deviceId (-1 = unclaimed).
    /** CELL_PAD_MAX_PORT_NUM. The PS3 exposes seven pad ports natively. */
    const val MAX_PADS = 7

    private val slots = IntArray(MAX_PADS) { -1 }
    // Ports a DualShock 3 driven straight over USB holds, as bits (see reserveDirectUsbSlot).
    @Volatile private var directUsbSlots = 0
    @Volatile private var pad2Enabled = false

    /**
     * Player slots the user pinned by hand, descriptor -> port.
     *
     * Keyed by InputDevice.descriptor, not deviceId: ids are reassigned on reconnect (the very
     * thing [forgetDevice] exists for), so an id-keyed pin would survive exactly one sleep/wake.
     * The descriptor is derived from the device's identity and is stable across reconnects.
     *
     * Auto-assignment is first-to-press, which is fine until two people care WHICH player they
     * are -- an external pad and a handheld's built-in controller cannot be told apart by press
     * order alone. A pin overrides that for the pads it names and leaves the rest automatic.
     */
    private val pinned = LinkedHashMap<String, Int>()
    private const val KEY_PINNED = "pad_router_pinned"

    /** The players the running game's launch named, over [pinned]. Never saved. */
    @Volatile private var session = SessionPins.NONE

    // Games start on their own thread while presses arrive on the main one.
    @Synchronized private fun updateSession(change: (SessionPins) -> SessionPins) {
        session = change(session)
    }

    private fun pinFor(descriptor: String?): Int? = session.pinFor(descriptor, pinned, allToPlayer1)

    /** Every controller plays as player 1 and the launch listed none to play as someone else. */
    private fun onlyPlayer1(): Boolean = allToPlayer1 && session.isEmpty()

    /** A game starts: re-pair, with the players its launch asked for ([SessionPins.clean]). */
    fun startSession(players: List<String>) {
        val next = if (players.all { it.isEmpty() }) SessionPins.NONE else
            SessionPins.of(players, connectedPads().map { it.descriptor } + syntheticDescriptors.values)
        updateSession { next }
        reset()
        if (!session.isEmpty()) android.util.Log.i(
            "ARMSX3-Launch",
            "controllers from the launch: " + players.joinToString(",") { it.take(8).ifEmpty { "-" } },
        )
    }

    /** The game is gone, and the players its launch asked for with it. */
    fun endSession() {
        if (session.isEmpty()) return
        updateSession { SessionPins.NONE }
        reset()
    }

    /**
     * Where a controller's rumble should go.
     *
     * Needed because a pad can ADVERTISE motors it cannot drive. A handheld that bridges an
     * external controller through its own HID node presents that node with a full vibrator
     * inventory -- ids, hasVibrator, the lot -- accepts every vibrate call without error, and
     * moves nothing, because it never forwards force feedback back to the pad. Nothing in the
     * API distinguishes that from a working motor, so the choice has to be the user's.
     */
    enum class RumbleMode { AUTO, CONTROLLER, DEVICE, OFF }

    private val rumbleModes = LinkedHashMap<String, RumbleMode>()
    private const val KEY_RUMBLE = "pad_router_rumble"

    /**
     * Every controller plays as player 1, whatever presses first and whatever is pinned.
     *
     * For playing alone on a handheld that gets docked: its own controls and a Bluetooth pad both
     * drive player 1, so picking either up just works. Without it the second one to press a
     * button became player 2 and the game ignored it.
     */
    @Volatile var allToPlayer1 = false
        private set
    private const val KEY_ALL_P1 = "pad_router_all_p1"

    fun setAllToPlayer1(on: Boolean) {
        // Pads delivered over USB change player with this: let go of what they hold first.
        UsbPadInput.resetAll()
        // Turned on mid-game it means every controller, the launch's own list included.
        if (on) updateSession { SessionPins.NONE }
        allToPlayer1 = on
        reset()
        com.armsx2.runtime.MainActivityRuntime.prefs.edit().putBoolean(KEY_ALL_P1, on).apply()
    }

    /** Load pins and rumble choices from prefs. Safe to call more than once. */
    fun loadPins() {
        pinned.clear()
        rumbleModes.clear()
        allToPlayer1 = runCatching {
            com.armsx2.runtime.MainActivityRuntime.prefs.getBoolean(KEY_ALL_P1, false)
        }.getOrDefault(false)
        runCatching {
            val raw = com.armsx2.runtime.MainActivityRuntime.prefs.getString(KEY_PINNED, null)
            if (raw != null) {
                val obj = org.json.JSONObject(raw)
                for (key in obj.keys()) {
                    val port = obj.optInt(key, -1)
                    if (port in 0 until MAX_PADS) pinned[key] = port
                }
            }
        }
        runCatching {
            val raw = com.armsx2.runtime.MainActivityRuntime.prefs.getString(KEY_RUMBLE, null)
            if (raw != null) {
                val obj = org.json.JSONObject(raw)
                for (key in obj.keys()) {
                    val name = obj.optString(key, "")
                    RumbleMode.entries.firstOrNull { it.name == name }?.let { rumbleModes[key] = it }
                }
            }
        }
    }

    /** Where this controller's rumble goes. */
    fun rumbleMode(descriptor: String?): RumbleMode =
        descriptor?.let { rumbleModes[it] } ?: RumbleMode.AUTO

    fun setRumbleMode(descriptor: String, mode: RumbleMode) {
        if (mode == RumbleMode.AUTO) rumbleModes.remove(descriptor) else rumbleModes[descriptor] = mode
        val obj = org.json.JSONObject()
        rumbleModes.forEach { (d, m) -> obj.put(d, m.name) }
        com.armsx2.runtime.MainActivityRuntime.prefs.edit().putString(KEY_RUMBLE, obj.toString()).apply()
    }

    private fun savePins() {
        val obj = org.json.JSONObject()
        pinned.forEach { (descriptor, port) -> obj.put(descriptor, port) }
        com.armsx2.runtime.MainActivityRuntime.prefs.edit()
            .putString(KEY_PINNED, obj.toString()).apply()
    }

    /** The user's saved pins, descriptor -> port. What plays right now is [activePin]. */
    fun pins(): Map<String, Int> = LinkedHashMap(pinned)

    /** The player this controller is pinned to in the running game, or null. */
    fun activePin(descriptor: String): Int? = pinFor(descriptor)

    /** The players a pin keeps for its controller in the running game. */
    fun reservedPorts(): Set<Int> = session.reservedPorts(pinned)

    /** True when this controller is pinned to some OTHER player than [port]. */
    fun pinnedElsewhere(descriptor: String?, port: Int): Boolean {
        val pin = pinFor(descriptor) ?: return false
        return pin != port
    }

    /**
     * Pin a controller to a player slot, or pass null to clear it.
     *
     * Several controllers can share a player: a handheld's own controls and the pad it is docked
     * with, both player 1. Pinning used to displace every other pin on that slot, so the second
     * controller always pushed the first off. A controller that merely auto-claimed the slot still
     * gives it up (both its claim here and the pin's), so the screen agrees with where input goes.
     */
    fun setPin(descriptor: String, port: Int?) {
        if (port != null && port !in 0 until MAX_PADS) return
        updateSession { it.repinned(descriptor, port) }
        if (port == null) {
            pinned.remove(descriptor)
        } else {
            pinned[descriptor] = port
            val claimed = slots[port]
            if (claimed >= 0) {
                val owner = descriptorOf(claimed)
                if (owner != descriptor && (owner == null || pinFor(owner) != port)) slots[port] = -1
            }
            for (i in slots.indices) {
                if (i != port && slots[i] >= 0 && descriptorOf(slots[i]) == descriptor) slots[i] = -1
            }
        }
        savePins()
    }

    private fun descriptorOf(deviceId: Int): String? =
        runCatching { InputDevice.getDevice(deviceId)?.descriptor }.getOrNull()

    /** One physical controller, as the settings screen lists it. */
    data class Pad(val descriptor: String, val name: String, val deviceId: Int)

    /** Connected gamepads, deduped to one entry per physical controller. */
    fun connectedPads(): List<Pad> {
        val out = LinkedHashMap<String, Pad>()
        for (id in runCatching { InputDevice.getDeviceIds() }.getOrDefault(IntArray(0))) {
            val dev = InputDevice.getDevice(id) ?: continue
            val src = dev.sources
            val isPad = (src and InputDevice.SOURCE_GAMEPAD) == InputDevice.SOURCE_GAMEPAD ||
                (src and InputDevice.SOURCE_JOYSTICK) == InputDevice.SOURCE_JOYSTICK
            if (!isPad) continue
            val descriptor = dev.descriptor ?: continue
            // A controller can enumerate as several nodes (a DualSense adds touchpad and motion
            // ones); keep the first GAMEPAD node, which is what claims a slot and carries the motor.
            out.getOrPut(descriptor) { Pad(descriptor, dev.name ?: "Controller", id) }
        }
        return out.values.toList()
    }

    /** Fired exactly once, the first time a second controller joins, so the app can
     *  react before any P2 input is sent. Ports 2-6 need no equivalent: the core opens
     *  every port up front, so they are live the moment a pad claims one. */
    @Volatile var onPlayer2Joined: (() -> Unit)? = null

    fun reset() {
        for (i in slots.indices) slots[i] = -1
        pad2Enabled = false
    }

    /** Release the slot a now-departed device held, so a re-enumerated controller re-claims from the
     *  top. Called on device removal: AYANEO handhelds power-cycle the built-in pad on sleep/wake and
     *  it comes back with a NEW deviceId — the stale id otherwise keeps owning Player 1's slot, and
     *  the woken pad claims slot 1 (an un-armed PS2 port 2), so gameplay input goes nowhere (#394). */
    fun forgetDevice(deviceId: Int) {
        if (deviceId < 0) return
        for (i in slots.indices) if (slots[i] == deviceId) slots[i] = -1
    }

    /** Free every slot whose claimed device is no longer connected. Called on resume / focus regain
     *  as a backstop for [forgetDevice] when the remove event landed while we were paused.
     *  [activeDeviceIds] is `InputDevice.getDeviceIds()`. */
    fun pruneStale(activeDeviceIds: IntArray) {
        for (i in slots.indices) {
            val id = slots[i]
            if (id >= 0 && id !in activeDeviceIds) slots[i] = -1
        }
    }

    /** True once a second controller has joined this session (P2 main is live). */
    fun coopActive(): Boolean = slots[1] != -1

    /** Android InputDevice id assigned to a unified pad slot, or -1 if unclaimed.
     *  Lets per-slot rumble buzz the right pad. */
    fun deviceIdForPort(port: Int): Int {
        if (port !in slots.indices) return -1

        // The slot holds the controller that last pressed something on this port. With several
        // controllers on one player, that is the one in the player's hands, so it gets the rumble.
        val claimed = slots[port]
        val claimedDev = if (claimed >= 0) runCatching { InputDevice.getDevice(claimed) }.getOrNull() else null
        if (onlyPlayer1()) {
            if (port != 0) return -1
            if (claimedDev != null) return claimed
            return connectedPads().firstOrNull()?.deviceId ?: -1
        }
        if (claimedDev != null && pinFor(claimedDev.descriptor) == port) return claimed

        // A PIN OUTRANKS AN AUTOMATIC CLAIM. Slots are filled first-to-press, so a pad can
        // auto-claim a port before the user ever states a preference -- on a handheld the built-in
        // pad usually claims 0, pushing an external controller to 1. Reading the slot first meant
        // the stale claim answered for the port the user had since assigned elsewhere, so a
        // DualSense pinned to player 1 still replied as player 2.
        //
        // Checked against connected pads, so a pin for a controller that is not plugged in
        // does not black-hole the port.
        for (pad in connectedPads()) {
            if (pinFor(pad.descriptor) == port) return pad.deviceId
        }

        // Drop the claim if the device is gone (ids are reassigned on every reconnect) or if it
        // has since been pinned to somebody else. Self-healing here keeps a stale slot from
        // outliving the session that made it.
        if (claimedDev != null && !pinnedElsewhere(claimedDev.descriptor, port)) return claimed
        if (claimed >= 0) slots[port] = -1
        return -1
    }

    /**
     * Map a physical input device to a PS3 pad port (0..6), claiming the next free
     * slot. Synthetic / virtual events (deviceId < 0)
     * and non-gamepad nodes never claim a slot — they're treated as Player 1.
     */
    /**
     * A pad we deliver ourselves, and the slot it belongs to.
     *
     * The USB takeover claims a controller's interface, which destroys its Android input device,
     * so its events are synthesised with an id no real device has. Without this they would fall
     * into the `deviceId < 0` case below and always play as player 1, silently ignoring the slot
     * the user pinned -- which is the one thing the pin exists to control.
     */
    @Volatile private var syntheticPads: Map<Int, Int> = emptyMap()
    // The descriptor each had as an Android device, when known: a launch lists it by that.
    @Volatile private var syntheticDescriptors: Map<Int, String> = emptyMap()

    fun setSyntheticPad(deviceId: Int, port: Int, descriptor: String? = null) {
        syntheticPads = syntheticPads + (deviceId to port.coerceIn(0, MAX_PADS - 1))
        if (descriptor != null) syntheticDescriptors = syntheticDescriptors + (deviceId to descriptor)
    }

    fun clearSyntheticPad(deviceId: Int) {
        syntheticPads = syntheticPads - deviceId
        syntheticDescriptors = syntheticDescriptors - deviceId
    }

    private fun syntheticPort(deviceId: Int): Int? {
        val given = syntheticPads[deviceId] ?: return null
        return session.listed(syntheticDescriptors[deviceId]) ?: if (allToPlayer1) 0 else given
    }

    fun hasDirectUsbPad(port: Int): Boolean = directUsbSlots and (1 shl port) != 0

    fun directUsbPadCount(): Int = Integer.bitCount(directUsbSlots)

    /**
     * The next port for a DualShock 3 driven straight over USB, held for it until
     * [releaseDirectUsbSlot], or null when none is free. [candidates] are the pad's own Android
     * nodes, whose claims and pins it may take over. The reservations outlive VM resets: the USB
     * connections stay open across games.
     */
    fun reserveDirectUsbSlot(candidates: List<Pad>): Int? {
        val connected = connectedPads()
        val available = (0 until MAX_PADS).filter { port ->
            !hasDirectUsbPad(port) && (port !in syntheticPads.values)
        }
        val port = available.firstOrNull { port ->
            val assigned = slots[port]
            val reservedByOther = connected.any { pad ->
                pinFor(pad.descriptor) == port && candidates.none { it.deviceId == pad.deviceId }
            }
            !reservedByOther &&
                (assigned == -1 || InputDevice.getDevice(assigned) == null ||
                    candidates.any { it.deviceId == assigned })
        } ?: return null
        directUsbSlots = directUsbSlots or (1 shl port)
        return port
    }

    fun releaseDirectUsbSlot(port: Int) {
        directUsbSlots = directUsbSlots and (1 shl port).inv()
    }

    /** Where a pad taken over on USB plays when no pin says otherwise. */
    fun defaultSyntheticPort(): Int =
        if (allToPlayer1) 0 else (0 until MAX_PADS).firstOrNull { !hasDirectUsbPad(it) } ?: 0

    /**
     * The port [deviceId] already holds, or -1. Never claims one, unlike [portForDevice]: a
     * controller's sensor stream is not a player pressing a button.
     */
    fun claimedPort(deviceId: Int): Int {
        if (onlyPlayer1()) {
            val ours = deviceId >= 0 || syntheticPads.containsKey(deviceId)
            return if (ours) 0 else -1
        }
        syntheticPort(deviceId)?.let { return it }
        for (i in slots.indices) if (slots[i] == deviceId) return i
        // Another controller pressed last on a player this one shares: it still holds that port.
        val descriptor = descriptorOf(deviceId) ?: return -1
        return pinFor(descriptor) ?: -1
    }

    fun portForDevice(deviceId: Int): Int {
        if (onlyPlayer1()) {
            // Remembered as the last to press, for rumble (deviceIdForPort). Only a real pad node:
            // a DualSense's touchpad node is not where its motors are.
            if (deviceId >= 0 && slots[0] != deviceId) {
                val src = runCatching { InputDevice.getDevice(deviceId)?.sources }.getOrNull() ?: 0
                if ((src and InputDevice.SOURCE_GAMEPAD) == InputDevice.SOURCE_GAMEPAD ||
                    (src and InputDevice.SOURCE_JOYSTICK) == InputDevice.SOURCE_JOYSTICK
                ) slots[0] = deviceId
            }
            return 0
        }
        // A pad delivered over USB (the takeover's synthetic ids) belongs to the port it was given.
        syntheticPort(deviceId)?.let { port ->
            if (port == 1 && !pad2Enabled) { pad2Enabled = true; onPlayer2Joined?.invoke() }
            return port
        }
        if (deviceId < 0) return 0
        // Fast path: already-claimed nodes (no InputDevice lookup).
        for (i in slots.indices) if (slots[i] == deviceId) return i
        val dev = InputDevice.getDevice(deviceId)
        // Joy-Cons enumerate as TWO InputDevices — the L and R
        // halves of ONE physical controller. Collapse BOTH onto Player 1 (port 0) so a
        // pair drives a single PS2 pad instead of splitting across P1/P2 (which made a
        // 1-player game respond to only one half, and a co-op game see two controllers).
        // They never claim a slot, so onPlayer2Joined stays silent for a lone pair. Gated
        // strictly on the Joy-Con ids — every other controller, a Switch Pro Controller
        // included, keeps its routing.
        if (dev != null && isJoyConHalf(dev.vendorId, dev.productId)) return 0
        // Only a real GAMEPAD/JOYSTICK node may claim a slot. One physical controller
        // (notably a DualSense over Bluetooth) enumerates as SEVERAL InputDevices — a
        // gamepad node PLUS a touchpad/mouse node. Gating claims to gamepad sources stops
        // a secondary node from eating a slot and splitting one pad across two players.
        val src = dev?.sources ?: 0
        val isPad = (src and InputDevice.SOURCE_GAMEPAD) == InputDevice.SOURCE_GAMEPAD ||
            (src and InputDevice.SOURCE_JOYSTICK) == InputDevice.SOURCE_JOYSTICK
        if (!isPad) return 0 // touchpad / mouse / keyboard node → treat as P1, don't claim
        // A hand-picked slot beats press order. Written into `slots` too, so everything reading
        // the live assignment agrees with the pin.
        val descriptor = dev?.descriptor
        if (descriptor != null) {
            updateSession { it.seen(descriptor) }
            pinFor(descriptor)?.let { port ->
                slots[port] = deviceId
                if (port == 1 && !pad2Enabled) { pad2Enabled = true; onPlayer2Joined?.invoke() }
                return port
            }
        }
        // Always all seven. The PS2 needed a multitap accessory to go past two
        // controllers; the PS3 does not -- extra pads simply connect, so gating
        // on a multitap toggle would cap us at two for no reason.
        val maxSlots = MAX_PADS
        val reserved = reservedPorts()
        for (i in 0 until maxSlots) {
            // A pinned slot belongs to its controller even while that controller is away;
            // handing it to the next pad to press a button is what the pin exists to prevent.
            if (i in reserved || hasDirectUsbPad(i)) continue
            if (slots[i] == -1) {
                slots[i] = deviceId
                if (i == 1 && !pad2Enabled) { pad2Enabled = true; onPlayer2Joined?.invoke() }
                return i
            }
        }
        return 0 // all slots taken -> fold into Player 1
    }
}
