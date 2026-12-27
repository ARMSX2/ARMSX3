package com.armsx3

import com.armsx2.GameInfo

/**
 * The Namco System 357/369 arcade games ARMSX3 knows: what plays them (the I/O board layout, the
 * USB keys, the board backup) is set up for these title IDs only.
 *
 * Arcade support ported from cAmSX3 by Psy3d (https://github.com/Psy3d/cAmSX3).
 */
object ArcadeGames {
    /** Title ID to the game's name. The title IDs are also the games' folder names. */
    val names: Map<String, String> = linkedMapOf(
        "T6AR00000" to "Tekken 6",
        "T6BR00000" to "Tekken 6 Bloodline Rebellion",
        "TTT2A0000" to "Tekken Tag Tournament 2",
        "TTT2U0000" to "Tekken Tag Tournament 2 Unlimited",
        "DBZBR0000" to "Dragon Ball Zenkai Battle Royale",
        "EXVSFB000" to "Mobile Suit Gundam Extreme Vs. Full Boost",
        "TAIKOGRN0" to "Taiko no Tatsujin",
        "DE4D00000" to "Dark Escape 4D",
        "DPSE00000" to "Deadstorm Pirates Special Edition",
        "SZAKB0000" to "Sailor Zombie",
        "RZST00000" to "Razing Storm",
    )

    fun isArcade(id: String?): Boolean = id != null && id.uppercase() in names

    fun isArcade(game: GameInfo?): Boolean = id(game) != null

    /**
     * The arcade title ID of [game], by serial, else by folder name: a scan right after a game is
     * added can list it before its PARAM.SFO serial is read.
     */
    fun id(game: GameInfo?): String? {
        if (game == null) return null
        game.serial?.uppercase()?.takeIf(names::containsKey)?.let { return it }
        return game.uri.lastPathSegment?.substringAfterLast('/')?.substringAfterLast(':')?.uppercase()
            ?.takeIf(names::containsKey)
    }

    /**
     * The arcade title ID in a boot path, or null: "<...>/T6AR00000/USRDIR/EBOOT.BIN", or the bare game
     * folder "<...>/T6AR00000", which is how the library starts a game.
     */
    fun idInPath(path: String): String? {
        val p = path.replace('\\', '/').uppercase() + "/"
        return names.keys.firstOrNull { p.contains("/$it/") }
    }

    /** Whether the game running now is an arcade game. */
    fun running(): Boolean = isArcade(com.armsx2.runtime.MainActivityRuntime.currentGame.value)
}
