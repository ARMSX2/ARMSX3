package com.armsx3

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

/** [SailorZombiePace]: the frame limit it reads, and that every patch the app names is in canary_patches.yml. */
class SailorZombiePaceTest {
    private fun config(global: String, own: String? = null): File {
        val dir = Files.createTempDirectory("cfg").toFile()
        File(dir, "config.yml").writeText("Video:\n  Second Frame Limit: 0\n  Frame limit: $global\n  Vblank Rate: 60\n")
        File(dir, "custom_configs").mkdirs()
        own?.let { File(dir, "custom_configs/config_SZAKB0000.yml").writeText("Video:\n  Frame limit: $it\n") }
        return dir
    }

    @Test
    fun readsTheLimitTheGameStartsWith() {
        assertFalse(SailorZombiePace.isNative(config("Auto")))
        assertTrue(SailorZombiePace.isNative(config("PS3 Native")))
        assertTrue(SailorZombiePace.isNative(config("\"PS3 Native\"")))
        assertTrue(SailorZombiePace.isNative(config("Auto", "PS3 Native")))
        assertFalse(SailorZombiePace.isNative(config("PS3 Native", "Auto")))
        assertFalse(SailorZombiePace.isNative(File("nowhere")))
    }

    /** The word is 0.6 on Auto and 1.5 on PS3 Native in every program: never both, never the wrong one. */
    @Test
    fun oneOfTheTwoForEveryProgram() {
        SailorZombiePace.wanted(false).forEach { (h, name, on) ->
            assertEquals(h in SailorZombiePace.old, name == SailorZombiePace.PACE)
            assertEquals(name == SailorZombiePace.PACE, on)
        }
        SailorZombiePace.wanted(true).forEach { (_, name, on) -> assertEquals(name == SailorZombiePace.NATIVE, on) }
        assertEquals(12, SailorZombiePace.wanted(true).map { it.first }.toSet().size)
    }

    @Test
    fun patchesAreInTheFile() {
        val yml = listOf("src/main/assets/canary_patches.yml", "app/src/main/assets/canary_patches.yml")
            .map(::File).first { it.isFile }.readText().replace("\r", "")
        fun entry(hash: String) = yml.substringAfter("\n$hash:\n", "").substringBefore("\nPPU-")
        SailorZombiePace.old.forEach { h ->
            assertTrue(h, entry(h).contains("\"${SailorZombiePace.QUEUES}\":"))
            assertTrue(h, entry(h).contains("\"${SailorZombiePace.PACE}\":"))
            assertTrue(h, entry(h).contains("0x00c989f8, 0x3f19999a"))
        }
        SailorZombiePace.new.forEach { h ->
            assertTrue(h, entry(h).contains("\"${SailorZombiePace.NATIVE}\":"))
            assertTrue(h, entry(h).contains("0x00c989f8, 0x3fc00000"))
        }
    }
}