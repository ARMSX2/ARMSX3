package com.armsx2.input

import android.view.MotionEvent
import kotlin.math.abs

/**
 * Multi-touch on a phone that runs the game at a lower resolution (Samsung's game mode).
 *
 * Compose finds the second and later fingers by their distance from the first one in SCREEN
 * coordinates, while the controls are laid out in WINDOW coordinates. The two normally have the
 * same spacing. When the system scales the app down they do not, and every finger but the first
 * lands beside its button.
 */
object FingerSpacing {
    /** How far apart, in pixels, the two spaces may put a finger before it counts as scaled. */
    private const val TOLERANCE = 1f

    /**
     * Whether any finger is a different distance from the first in the two spaces, along one axis.
     * [offset] is a finger's screen coordinate minus its window coordinate: the same for all of
     * them when the spacing matches.
     */
    internal fun differs(fingers: Int, offset: (Int) -> Float): Boolean {
        if (fingers < 2) return false
        val first = offset(0)
        return (1 until fingers).any { abs(offset(it) - first) > TOLERANCE }
    }

    /**
     * Hands [ev] to [dispatch], or a copy whose screen spacing equals its window spacing when the
     * two differ. The first finger and all window coordinates are the same in the copy.
     */
    fun dispatch(ev: MotionEvent, dispatch: (MotionEvent) -> Boolean): Boolean {
        val fingers = ev.pointerCount
        val scaled = differs(fingers) { ev.getRawX(it) - ev.getX(it) } ||
            differs(fingers) { ev.getRawY(it) - ev.getY(it) }
        if (!scaled) return dispatch(ev)

        val copy = respaced(ev)
        try {
            return dispatch(copy)
        } finally {
            copy.recycle()
        }
    }

    private fun respaced(ev: MotionEvent): MotionEvent {
        val toScreenX = ev.rawX - ev.x
        val toScreenY = ev.rawY - ev.y
        val ids = Array(ev.pointerCount) { finger ->
            MotionEvent.PointerProperties().apply { ev.getPointerProperties(finger, this) }
        }

        fun onScreen(fill: (Int, MotionEvent.PointerCoords) -> Unit) = Array(ids.size) { finger ->
            MotionEvent.PointerCoords().apply {
                fill(finger, this)
                x += toScreenX
                y += toScreenY
            }
        }

        // A move carries the older positions since the last frame first, then the current one.
        val samples = List(ev.historySize) { past ->
            ev.getHistoricalEventTime(past) to onScreen { finger, to -> ev.getHistoricalPointerCoords(finger, past, to) }
        } + (ev.eventTime to onScreen(ev::getPointerCoords))

        val (startTime, startCoords) = samples.first()
        val copy = MotionEvent.obtain(
            ev.downTime, startTime, ev.action, ids.size, ids, startCoords, ev.metaState, ev.buttonState,
            ev.xPrecision, ev.yPrecision, ev.deviceId, ev.edgeFlags, ev.source, ev.flags,
        )
        samples.drop(1).forEach { (time, coords) -> copy.addBatch(time, coords, ev.metaState) }
        // Built in screen coordinates. This moves only the window ones back.
        copy.offsetLocation(-toScreenX, -toScreenY)
        return copy
    }
}
