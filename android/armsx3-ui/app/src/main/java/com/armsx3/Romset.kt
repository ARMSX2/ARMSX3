package com.armsx3

import com.armsx2.GameInfo
import java.io.File
import java.io.RandomAccessFile
import java.util.concurrent.ConcurrentHashMap
import java.util.zip.CRC32

/**
 * Which cAm romset a game folder is from: 2.0 (USB key folders, needs what [ArcadePack] sets up for it) or
 * 3.0 (keys and controls inside the games).
 *
 * Told by the game's main program, which differs in all 11. A DONGLE folder says nothing: Tag 2
 * Unlimited, Gundam and Deadstorm have none in 2.0 either, and [ArcadePack] makes empty ones. Seven
 * programs changed size; for the other four one 4 KB block is checked, away from the code that a
 * changed player name rewrites and the same in every spare EBOOT the set ships.
 *
 * From cAmSX3 by Psy3d (https://github.com/Psy3d/cAmSX3).
 */
object Romset {
    const val V2 = "2.0"
    const val V3 = "3.0"

    private class Mark(val file: String, val size2: Long, val size3: Long, val offset: Long = 0, val crc2: Long = 0, val crc3: Long = 0)

    private val marks = mapOf(
        "T6AR00000" to Mark("USRDIR/GAME_113.SELF", 8816768, 8814032),
        "T6BR00000" to Mark("USRDIR/GAME_208.SELF", 8230704, 8227960),
        "TTT2A0000" to Mark("USRDIR/GAME0150.SELF", 17789200, 17786456),
        "TTT2U0000" to Mark("USRDIR/GAME0180.SELF", 17941652, 17936976),
        "DE4D00000" to Mark("USRDIR/EBOOT.BIN", 8762992, 8760248),
        "DPSE00000" to Mark("USRDIR/EBOOT.BIN", 18859036, 18856600),
        "RZST00000" to Mark("USRDIR/EBOOT.BIN", 11958208, 11955472),
        "SZAKB0000" to Mark("USRDIR/EBOOT.BIN", 14051560, 14051560, 0x4b2000, 0x6eb82751, 0x82c6f4be),
        "TAIKOGRN0" to Mark("USRDIR/EBOOT.BIN", 17779760, 17779760, 0x287000, 0x5b9a54f5, 0x4e504626),
        "DBZBR0000" to Mark("USRDIR/26.01/game.self", 16777000, 16777000, 0xa6d000, 0x7030f5f4, 0x27c5ab27),
        "EXVSFB000" to Mark("USRDIR/GEF/patch_21_02/GAME.SELF", 16423432, 16423432, 0x74000, 0x47c1b05c, 0xbc1c91b1),
    )

    /** Library entry (its uri) to romset, as last read. */
    val labels = ConcurrentHashMap<String, String>()

    /** The romset of game [id] in [folder], or null for a program neither set has. */
    fun of(id: String, folder: File): String? {
        val mark = marks[id] ?: return null
        val file = File(folder, mark.file)
        val size = file.length()
        if (mark.size2 != mark.size3) return when (size) { mark.size2 -> V2; mark.size3 -> V3; else -> null }
        if (size != mark.size2) return null
        val crc = runCatching {
            RandomAccessFile(file, "r").use { f ->
                val block = ByteArray(4096)
                f.seek(mark.offset)
                f.readFully(block)
                CRC32().apply { update(block) }.value
            }
        }.getOrNull()
        return when (crc) { mark.crc2 -> V2; mark.crc3 -> V3; else -> null }
    }

    /** The romset of the arcade game being started: [path] as the library has it, [target] as the core gets it. */
    fun ofBoot(path: String, target: String): String? {
        val id = ArcadeGames.idInPath(target) ?: return null
        val real = if (path.startsWith("content://")) com.armsx2.storage.ContentUri.sharedStoragePath(android.net.Uri.parse(path)) else target
        val folder = real?.let { r -> generateSequence(File(r)) { it.parentFile }.firstOrNull { it.name.equals(id, ignoreCase = true) } }
        return folder?.let { of(id, it) } ?: labels[path]
    }

    /** Reads the romset of every arcade game in the library. Off the main thread. */
    fun read(games: List<GameInfo>) {
        val found = games.mapNotNull { g ->
            val id = ArcadeGames.id(g) ?: return@mapNotNull null
            val folder = ArcadePack.gameFolder(g, id) ?: return@mapNotNull null
            of(id, folder)?.let { g.uri.toString() to it }
        }.toMap()
        labels.keys.retainAll(found.keys)
        labels.putAll(found)
    }
}
