package com.armsx2.config

import com.armsx2.config.GameSettingsTransfer.Contents
import com.armsx2.config.GameSettingsTransfer.GameSet
import com.armsx2.config.GameSettingsTransfer.Here
import com.armsx2.config.GameSettingsTransfer.PatchSwitch
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** What a game's set keeps on its way through a file, and what it leaves out. */
class GameSettingsTransferTest {
    private val uncharted = "BCUS98103"
    private val layout = """{"buttons":[{"id":"DPAD","x":0.2,"y":0.5}]}"""
    private val prefs: Map<String, Any> = mapOf(
        "config.global" to """{"eeCycleRate":1}""",
        "config.coreOverrides" to """{"Video@@Vblank Rate":"60"}""",
        "config.game.$uncharted" to """{"eeCycleRate":2}""",
        "config.coreOverrides.game.$uncharted" to """{"Core@@SPU Block Size":"\"Mega\""}""",
        "configDb.ignore.$uncharted" to """["Core@@Max LLVM Compile Threads"]""",
        "game.$uncharted.pad.map.cross" to 97,
        "game.$uncharted.p2.pad.lstick.mode" to "dpad",
        "game.$uncharted.pad.stick.sensitivity.r" to 1.4f,
        "game.$uncharted.pad.gyro.invertX" to true,
        "game.$uncharted.touch.directions" to 1,
        "touch.layout.game.$uncharted.portrait" to layout,
        "touch.active.game.BLUS30443" to "Fighting",
        "touch.profiles" to """[{"name":"Fighting","layout":$layout}]""",
        "touch.layout.game.crc.12345678" to layout,
        "config.game.My disc v1.2" to """{"eeCycleRate":3}""",
        "pad.map.cross" to 96,
    )
    private fun here(patches: Set<Pair<String, String>> = emptySet()) =
        Here({ null }, { false }, { it != "Core@@Gone" }, { patches })

    private fun file(games: Map<String, GameSet>, global: GameSet? = null) =
        GameSettingsTransfer.read(GameSettingsTransfer.write(Contents("1.9.10", games, global)).toString().byteInputStream())!!

    @Test fun everythingAGameHasComesThroughTheFile() {
        val stored = GameSettingsTransfer.gather(prefs)
        assertEquals(setOf(uncharted, "BLUS30443", "My disc v1.2"), stored.games.keys)
        val patches = listOf(PatchSwitch("PPU-1", "60 FPS", true), PatchSwitch("PPU-1", "Fix", false))
        val read = file(stored.games.mapValues { it.value.copy(patches = patches) }, stored.global)
        val plan = GameSettingsTransfer.plan(read, here(setOf("PPU-1" to "60 FPS", "PPU-1" to "Fix")))
        val set = plan.games.single { it.key == uncharted }
        assertTrue("${set.unknown} ${set.unreadable}", set.unknown.isEmpty() && set.unreadable.isEmpty())
        assertEquals(2, set.set.settings!!.getInt("eeCycleRate"))
        assertEquals(mapOf("Core@@SPU Block Size" to "\"Mega\""), set.set.core)
        assertEquals(setOf("Core@@Max LLVM Compile Threads"), set.set.databaseOff)
        assertEquals(
            mapOf("pad.map.cross" to 97, "p2.pad.lstick.mode" to "dpad", "pad.stick.sensitivity.r" to 1.4f,
                "pad.gyro.invertX" to true, "touch.directions" to 1),
            set.set.controls,
        )
        assertEquals(setOf(GameSettingsTransfer.PORTRAIT), set.set.touch!!.keys)
        assertEquals(patches, set.set.patches)
        // The layout of the touch profile the game uses, as the profile itself is not in the file.
        assertEquals(setOf(GameSettingsTransfer.LANDSCAPE), plan.games.single { it.key == "BLUS30443" }.set.touch!!.keys)
        assertEquals(1, plan.global!!.set.settings!!.getInt("eeCycleRate"))
        assertEquals(mapOf("Video@@Vblank Rate" to "60"), plan.global!!.set.core)
    }

    @Test fun everySettingThisVersionWritesIsKept() {
        val all = Settings().toJson()
        val entry = GameSettingsTransfer.plan(file(mapOf(uncharted to GameSet(settings = all))), here()).games.single()
        assertEquals(emptyList<String>(), entry.unknown + entry.unreadable)
        assertEquals(all.keys().asSequence().toSet(), entry.set.settings!!.keys().asSequence().toSet())
    }

    @Test fun whatThisVersionCannotUseIsLeftOutAndNamed() {
        val set = GameSet(
            settings = JSONObject("""{"eeCycleRate":"two","notASetting":1}"""),
            core = mapOf("Core@@Gone" to "1", "Core@@Kept" to "2"),
            controls = mapOf("pad.map.cross" to "x", "pad.dpadAsLeftStick" to true, "ui.theme" to 1),
            patches = listOf(PatchSwitch("PPU-1", "60 FPS", true)),
        )
        val entry = GameSettingsTransfer.plan(file(mapOf(uncharted to set)), here()).games.single()
        assertEquals(setOf("notASetting", "Gone", "ui.theme"), entry.unknown.toSet())
        assertEquals(setOf("eeCycleRate", "pad.map.cross"), entry.unreadable.toSet())
        assertEquals(listOf("60 FPS"), entry.missingPatches)
        // None of these could be read, so what the game has here stays.
        assertNull(entry.set.settings)
        assertNull(entry.set.patches)
        assertEquals(mapOf("Core@@Kept" to "2"), entry.set.core)
        assertEquals(mapOf("pad.dpadAsLeftStick" to true), entry.set.controls)
    }

    @Test fun theSettingsFileInTheDataFolderSaysNothingAboutTheOtherParts() {
        val read = GameSettingsTransfer.parse("""{"global":{"eeCycleRate":1},"games":{"$uncharted":{"eeCycleRate":2}}}""")!!
        val set = GameSettingsTransfer.plan(read, here()).games.single().set
        assertEquals(2, set.settings!!.getInt("eeCycleRate"))
        assertNull(set.core)
        assertNull(set.controls)
        assertNull(set.patches)
    }

    @Test fun oneGamesOldExportGoesToTheGameItIsImportedFor() {
        val read = GameSettingsTransfer.parse("""{"eeCycleRate":2}""")!!
        assertTrue(GameSettingsTransfer.plan(read, here()).games.isEmpty())
        assertEquals("BCES00065", GameSettingsTransfer.plan(read, here(), only = "BCES00065").games.single().key)
    }

    @Test fun aBackupGivesThePreferencesInIt() {
        val xml = buildString {
            append("<?xml version='1.0' encoding='utf-8' standalone='yes' ?>\n<map>\n")
            for ((k, v) in prefs) when (v) {
                is String -> append("<string name=\"$k\">").append(v.replace("&", "&amp;").replace("<", "&lt;").replace("\"", "&quot;")).append("</string>\n")
                is Int -> append("<int name=\"$k\" value=\"$v\" />\n")
                is Float -> append("<float name=\"$k\" value=\"$v\" />\n")
                is Boolean -> append("<boolean name=\"$k\" value=\"$v\" />\n")
            }
            append("<set name=\"s\"><string>a</string></set>\n</map>\n")
        }
        val zip = ByteArrayOutputStream().also { out ->
            ZipOutputStream(out).use { z ->
                for ((name, text) in listOf("armsx3-backup.json" to """{"versionName":"1.9.8"}""", "prefs/ARMSX2.xml" to xml)) {
                    z.putNextEntry(ZipEntry(name)); z.write(text.toByteArray()); z.closeEntry()
                }
            }
        }.toByteArray()
        val read = GameSettingsTransfer.read(ByteArrayInputStream(zip))!!
        assertEquals("1.9.8", read.version)
        assertEquals(GameSettingsTransfer.gather(prefs).games.keys, read.games.keys)
        assertEquals(GameSettingsTransfer.gather(prefs).games[uncharted]!!.controls, read.games[uncharted]!!.controls)
    }

    @Test fun otherFilesAreNotSettings() {
        assertNull(GameSettingsTransfer.read("hello".byteInputStream()))
        assertNull(GameSettingsTransfer.read("PK not a zip".byteInputStream()))
        assertNull(GameSettingsTransfer.read(ByteArray(0).inputStream()))
    }

    @Test fun theQuestionNamesWhatItLeavesOut() {
        val read = file(mapOf(uncharted to GameSet(settings = JSONObject("""{"eeCycleRate":2,"notASetting":1}"""))))
        val text = GameSettingsTransfer.describe(GameSettingsTransfer.plan(read, here()), { it })
        assertTrue(text, "notASetting" in text && "app.gameSettings.replaceNote" in text)
        assertFalse(text, "app.gameSettings.globalNote" in text)
    }
}
