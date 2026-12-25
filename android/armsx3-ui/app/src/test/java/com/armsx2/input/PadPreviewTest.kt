package com.armsx2.input

import android.view.KeyEvent
import org.junit.Assert.assertEquals
import org.junit.Test

class PadPreviewTest {
    private fun targets(
        held: Set<Int> = emptySet(), hatX: Int = 0, hatY: Int = 0,
        left: Float = -1f, right: Float = -1f, targetOf: (Int) -> Int? = { it },
    ) = PadPreview.targets(held, hatX, hatY, left, right, targetOf)

    @Test fun `a hat direction is a d-pad press`() {
        assertEquals(setOf(KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_LEFT), targets(hatX = -1, hatY = -1))
        assertEquals(setOf(KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_DPAD_RIGHT), targets(hatX = 1, hatY = 1))
    }

    @Test fun `a trigger at rest, or without an axis, is not pressed`() {
        assertEquals(emptySet<Int>(), targets(left = 0f, right = 0.05f))
        assertEquals(setOf(KeyEvent.KEYCODE_BUTTON_L2), targets(left = 0.2f))
        assertEquals(setOf(KeyEvent.KEYCODE_BUTTON_R2), targets(held = setOf(KeyEvent.KEYCODE_BUTTON_R2)))
    }

    @Test fun `every button goes through the mapping, and an unmapped one shows nothing`() {
        val swap = mapOf(
            KeyEvent.KEYCODE_BUTTON_A to KeyEvent.KEYCODE_BUTTON_B,
            KeyEvent.KEYCODE_BUTTON_L2 to KeyEvent.KEYCODE_BUTTON_L1,
        )
        assertEquals(
            setOf(KeyEvent.KEYCODE_BUTTON_B, KeyEvent.KEYCODE_BUTTON_L1),
            targets(held = setOf(KeyEvent.KEYCODE_BUTTON_A, KeyEvent.KEYCODE_BUTTON_Y), left = 1f) { swap[it] },
        )
    }
}
