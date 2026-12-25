package com.armsx2.config

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ResolutionStepsTest {
    @Test fun wholeStepsGoOneAtATime() {
        assertEquals(3f, ResolutionSteps.next(2f, 1))
        assertEquals(1f, ResolutionSteps.next(2f, -1))
    }

    @Test fun aScaleBetweenStepsGoesToTheNearerOne() {
        assertEquals(2f, ResolutionSteps.next(2.5f, -1))
        assertEquals(3f, ResolutionSteps.next(2.5f, 1))
        assertEquals(1f, ResolutionSteps.next(1.07f, -1))
    }

    @Test fun belowNativeUsesTheFractions() {
        assertEquals(0.25f, ResolutionSteps.next(0.5f, -1))
        assertEquals(0.75f, ResolutionSteps.next(0.5f, 1))
        assertEquals(1f, ResolutionSteps.next(0.75f, 1))
    }

    @Test fun theEndsStay() {
        assertEquals(1f, ResolutionSteps.next(1f, -1))
        assertEquals(0.25f, ResolutionSteps.next(0.25f, -1))
        assertEquals(8f, ResolutionSteps.next(8f, 1))
        assertEquals(10f, ResolutionSteps.next(10f, 1))
    }

    @Test fun neverGoesTheOtherWay() {
        for (i in 1..1000) {
            val s = i / 100f
            assertTrue("down from $s", ResolutionSteps.next(s, -1) <= s)
            assertTrue("up from $s", ResolutionSteps.next(s, 1) >= s)
        }
    }

    @Test fun labels() {
        assertEquals("2x", ResolutionSteps.label(2f))
        assertEquals("0.5x", ResolutionSteps.label(0.5f))
        assertEquals("1.07x", ResolutionSteps.label(1.07f))
    }
}
