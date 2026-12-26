package com.armsx2.input

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FingerSpacingTest {
    /** Fingers at these screen positions, in a window at [origin] drawn at [scale]. */
    private fun differs(vararg screen: Float, scale: Float = 1f, origin: Float = 0f) =
        FingerSpacing.differs(screen.size) { screen[it] - (screen[it] - origin) * scale }

    @Test fun fullResolutionIsLeftAlone() = assertFalse(differs(300f, 2100f))

    @Test fun splitScreenIsLeftAlone() = assertFalse(differs(1300f, 2100f, origin = 1200f))

    @Test fun oneFingerIsLeftAlone() = assertFalse(differs(2100f, scale = 0.75f))

    @Test fun roundingIsLeftAlone() = assertFalse(FingerSpacing.differs(2) { it * 0.9f })

    @Test fun aScaledGameIsCorrected() = assertTrue(differs(300f, 2100f, scale = 0.75f))

    @Test fun theThirdFingerCounts() = assertTrue(differs(300f, 300f, 2100f, scale = 0.75f))
}
