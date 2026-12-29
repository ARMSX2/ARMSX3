package com.armsx2.config

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** An in-game change to the shader chain or Scaling Mode must write both keys, any other change neither. */
class LiveScalingTest {
    private val shaderOn = Settings(shaderChainEnabled = true, shaderChainPreset = "/a.slangp", casMode = 1)

    private fun written(before: Settings, after: Settings) =
        Settings.outputScalingKeys.filter { it !in after.liveBaseline(before) }

    @Test fun switchingTheShaderOffPutsScalingModeBack() =
        assertEquals(Settings.outputScalingKeys, written(shaderOn, shaderOn.copy(shaderChainEnabled = false)))

    @Test fun pickingNoPresetPutsScalingModeBack() =
        assertEquals(Settings.outputScalingKeys, written(shaderOn, shaderOn.copy(shaderChainPreset = "")))

    @Test fun switchingTheShaderOnWritesBoth() =
        assertEquals(Settings.outputScalingKeys, written(shaderOn.copy(shaderChainEnabled = false), shaderOn))

    @Test fun changingScalingModeKeepsTheShader() =
        assertEquals(Settings.outputScalingKeys, written(shaderOn, shaderOn.copy(casMode = 2)))

    @Test fun otherChangesLeaveBothAlone() {
        val after = shaderOn.copy(shaderChainScale = 50)
        assertTrue(written(shaderOn, after).isEmpty())
        assertEquals("100", after.liveBaseline(shaderOn.copy(shaderChainScale = 100))["EmuCore/GS\u0000ShaderChainScale"])
    }
}
