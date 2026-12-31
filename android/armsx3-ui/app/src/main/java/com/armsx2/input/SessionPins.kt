package com.armsx2.input

/**
 * Which controller is which player for one game, as the app that launched it asked (the
 * [EXTRA_PLAYERS] extra, issue #447). Laid over the pins the user saved (see [PadRouter]) and
 * never written to them.
 *
 * [present] is the listed controllers seen connected in this session. A player is only taken from
 * the saved pins and the automatic order once their controller has turned up: a launcher naming one
 * that is switched off must not leave the pad that is there without its player.
 */
internal class SessionPins(private val pins: Map<String, Int>, private val present: Set<String>) {
    private val heldPorts = pins.filterKeys { it in present }.values.toSet()

    fun isEmpty(): Boolean = pins.isEmpty()

    /** The player the launch gave this controller, or null when it is not listed. */
    fun listed(descriptor: String?): Int? = descriptor?.let { pins[it] }

    /**
     * The player this controller is pinned to. A saved pin whose player a listed controller holds
     * is set aside, so that controller is assigned automatically. [allToPlayer1] still covers the
     * controllers the launch did not list.
     */
    fun pinFor(descriptor: String?, saved: Map<String, Int>, allToPlayer1: Boolean): Int? {
        if (descriptor == null) return null
        if (isEmpty()) return saved[descriptor]
        return pins[descriptor]
            ?: if (allToPlayer1) 0 else saved[descriptor]?.takeIf { it !in heldPorts }
    }

    /** The players a pin keeps for its controller. A listed controller's saved player is free. */
    fun reservedPorts(saved: Map<String, Int>): Set<Int> =
        heldPorts + saved.filterKeys { it !in pins }.values

    fun seen(descriptor: String): SessionPins =
        if (descriptor !in pins || descriptor in present) this else SessionPins(pins, present + descriptor)

    /** The user picked a player by hand mid-game: their choice, not the launch's, from here on. */
    fun repinned(descriptor: String, port: Int?): SessionPins = when {
        isEmpty() -> this
        port == null -> SessionPins(pins - descriptor, present)
        else -> SessionPins(pins + (descriptor to port), present + descriptor)
    }

    companion object {
        /** String array of InputDevice.getDescriptor() values: player 1 first, "" to skip one. */
        const val EXTRA_PLAYERS = "controller_players"

        /** Android's descriptors are 40 characters; anything far past that is not one. */
        private const val MAX_DESCRIPTOR = 256

        val NONE = SessionPins(emptyMap(), emptySet())

        /**
         * The extra as another app sent it, made safe: one entry per player at most, and "" for
         * anything that names no controller or names one already listed.
         */
        fun clean(raw: Array<out String?>?): List<String> {
            val seen = HashSet<String>()
            return raw.orEmpty().take(PadRouter.MAX_PADS).map { entry ->
                entry?.takeIf { it.isNotBlank() && it.length <= MAX_DESCRIPTOR && seen.add(it) }.orEmpty()
            }
        }

        fun of(players: List<String>, connected: Collection<String>): SessionPins {
            val pins = LinkedHashMap<String, Int>()
            players.forEachIndexed { port, descriptor -> if (descriptor.isNotEmpty()) pins[descriptor] = port }
            return if (pins.isEmpty()) NONE else SessionPins(pins, connected.filterTo(HashSet()) { it in pins })
        }
    }
}
