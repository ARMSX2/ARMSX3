package com.armsx2.config

/**
 * The internal resolutions the Increase and Decrease Resolution hotkeys step through: the whole
 * multipliers, and below native the three fractions the settings list offers.
 */
object ResolutionSteps {
    private val STEPS = listOf(0.25f, 0.5f, 0.75f, 1f, 2f, 3f, 4f, 5f, 6f, 7f, 8f)

    /**
     * The next step from [current] towards [dir] (above 0 is up). A scale between two steps goes to
     * the nearer one that way, so Decrease never raises it nor Increase lowers it. With no step left
     * that way it stays as it is, and Decrease stops at native: going below it is chosen in settings.
     */
    fun next(current: Float, dir: Int): Float = when {
        dir > 0 -> STEPS.firstOrNull { it > current } ?: current
        current >= 1f -> STEPS.lastOrNull { it < current && it >= 1f } ?: current
        else -> STEPS.lastOrNull { it < current } ?: current
    }

    /** "2x", "0.5x". */
    fun label(scale: Float): String =
        if (scale == scale.toInt().toFloat()) "${scale.toInt()}x" else "${scale}x"
}
