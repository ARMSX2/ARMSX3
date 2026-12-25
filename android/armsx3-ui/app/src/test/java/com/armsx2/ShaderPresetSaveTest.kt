package com.armsx2

import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Test

/** What a saved shader preset stands on ([ShaderParams.resolveSaved]). */
class ShaderPresetSaveTest {
    private val root: File = Files.createTempDirectory("shaders").toFile().canonicalFile
    private val dir = File(root, "user").apply { mkdirs() }
    private val pack = File(root, "pack/crt.slangp").apply { parentFile!!.mkdirs(); writeText("shaders = 1\n") }

    private fun saved(name: String, text: String) = File(dir, "$name.slangp").apply { writeText(text) }

    @Test fun aPackPresetStandsOnItself() {
        assertEquals(pack to emptyMap<String, String>(), ShaderParams.resolveSaved(pack, dir))
    }

    @Test fun aSavedPresetGivesItsPackPresetAndEveryValueOnTheWay() {
        saved("a", "#reference \"../pack/crt.slangp\"\n\ngamma = \"1.0\"\nmask = \"2.0\"\n")
        val b = saved("b", "#reference \"a.slangp\"\n\ngamma = \"3.0\"\n")
        assertEquals(pack to mapOf("gamma" to "3.0", "mask" to "2.0"), ShaderParams.resolveSaved(b, dir))
    }

    @Test fun aPresetReferringToItselfEnds() {
        val a = saved("a", "#reference \"a.slangp\"\ngamma = \"1.0\"\n")
        assertEquals(a, ShaderParams.resolveSaved(a, dir).first)
    }

    @Test fun aWholePresetInTheFolderIsLeftWhole() {
        val a = saved("a", "shaders = 1\nshader0 = \"x.slang\"\ngamma = \"1.0\"\n")
        assertEquals(a to emptyMap<String, String>(), ShaderParams.resolveSaved(a, dir))
    }
}
