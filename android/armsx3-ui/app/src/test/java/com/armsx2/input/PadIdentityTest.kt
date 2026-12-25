package com.armsx2.input

import android.view.MotionEvent
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PadIdentityTest {
    @Test fun onlyJoyConHalvesShareAPort() {
        assertTrue(PadRouter.isJoyConHalf(0x057E, 0x2006))
        assertTrue(PadRouter.isJoyConHalf(0x057E, 0x2007))
        assertTrue(PadRouter.isJoyConHalf(0x057E, 0x200E))
        assertFalse(PadRouter.isJoyConHalf(0x057E, 0x2009)) // Switch Pro Controller
        assertFalse(PadRouter.isJoyConHalf(0x045E, 0x2006))
    }

    private val sticks = listOf(MotionEvent.AXIS_X, MotionEvent.AXIS_Y, MotionEvent.AXIS_RX, MotionEvent.AXIS_RY)
    private val zs = listOf(MotionEvent.AXIS_Z, MotionEvent.AXIS_RZ)
    private fun clone(flats: Map<Int, Float>) = SonyPadLayout.isXpadClone { flats[it] }

    @Test fun anXboxCloneIsKnownByItsDeadZones() {
        assertTrue(clone(sticks.associateWith { 0.0039f } + zs.associateWith { 0f }))
    }

    @Test fun ordinaryPadsAreLeftAlone() {
        // Generic HID driver: every axis has the same dead zone.
        assertFalse(clone((sticks + zs).associateWith { 0.0627f }))
        // No dead zones at all.
        assertFalse(clone((sticks + zs).associateWith { 0f }))
        // Right stick on Z/RZ and no RX/RY.
        assertFalse(clone(mapOf(MotionEvent.AXIS_X to 0.004f, MotionEvent.AXIS_Y to 0.004f) + zs.associateWith { 0f }))
        // A layout file of its own: it has trigger axes.
        assertFalse(clone(sticks.associateWith { 0.004f } + zs.associateWith { 0f } +
            mapOf(MotionEvent.AXIS_LTRIGGER to 0f, MotionEvent.AXIS_RTRIGGER to 0f)))
    }
}
