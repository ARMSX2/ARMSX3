package com.armsx3

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** Every per-game arcade setting hangs on finding the game in its boot path. */
class ArcadeGamesPathTest {
    @Test
    fun findsTheGameInEveryKindOfBootPath() = ArcadeGames.names.keys.forEach { id ->
        listOf("/games/$id", "/games/$id/", "/games/$id/USRDIR/EBOOT.BIN", "/games/${id.lowercase()}")
            .forEach { assertEquals(it, id, ArcadeGames.idInPath(it)) }
    }

    @Test
    fun ignoresOtherFolders() =
        listOf("", "/games/BLUS30160", "/games/DE4D00000_old", "/games/xDE4D00000")
            .forEach { assertNull(it, ArcadeGames.idInPath(it)) }
}
