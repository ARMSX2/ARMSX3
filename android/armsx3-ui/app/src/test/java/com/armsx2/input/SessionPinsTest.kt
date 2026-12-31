package com.armsx2.input

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SessionPinsTest {
    private fun session(vararg players: String, connected: List<String> = players.toList()) =
        SessionPins.of(SessionPins.clean(arrayOf(*players)), connected)

    private fun SessionPins.port(descriptor: String?, saved: Map<String, Int> = emptyMap(), all: Boolean = false) =
        pinFor(descriptor, saved, all)

    @Test fun anythingAnotherAppSendsIsMadeSafe() {
        assertEquals(emptyList<String>(), SessionPins.clean(null))
        assertEquals(emptyList<String>(), SessionPins.clean(emptyArray()))
        assertEquals(
            listOf("a", "", "", "", "b", "", ""),
            SessionPins.clean(arrayOf("a", null, "", "a", "b", " ", "x".repeat(1_000_000), "eighth")),
        )
        assertTrue(session("", "", "").isEmpty())
    }

    @Test fun withoutAListTheSavedPinsStand() {
        val saved = mapOf("a" to 0, "b" to 3)
        assertEquals(3, SessionPins.NONE.port("b", saved))
        assertEquals(3, SessionPins.NONE.port("b", saved, all = true))
        assertNull(SessionPins.NONE.port("c", saved))
        assertNull(SessionPins.NONE.port(null, saved))
        assertEquals(setOf(0, 3), SessionPins.NONE.reservedPorts(saved))
    }

    @Test fun theListIsInPlayerOrderAndSkipsEmptyOnes() {
        val s = session("a", "", "c")
        assertEquals(0, s.port("a"))
        assertEquals(2, s.port("c"))
        assertNull(s.port("other"))
        assertEquals(setOf(0, 2), s.reservedPorts(emptyMap()))
    }

    @Test fun theListBeatsTheSavedPinAndFreesItsPlayer() {
        val saved = mapOf("a" to 0, "b" to 1)
        val s = session("", "a")
        assertEquals(1, s.port("a", saved))
        // b's saved player is a's for this game, so b is automatic, and a's own player is free.
        assertNull(s.port("b", saved))
        assertEquals(setOf(1), s.reservedPorts(saved))
        // A swap of two saved controllers keeps both pinned.
        val swapped = session("b", "a")
        assertEquals(0, swapped.port("b", saved))
        assertEquals(1, swapped.port("a", saved))
    }

    @Test fun aListedControllerThatIsAwayTakesNothingUntilItConnects() {
        val saved = mapOf("b" to 0)
        val away = session("a", connected = listOf("b"))
        assertEquals(0, away.port("b", saved))
        assertEquals(emptySet<Int>(), away.reservedPorts(emptyMap()))
        val back = away.seen("a")
        assertEquals(0, back.port("a", saved))
        assertNull(back.port("b", saved))
        // Once seen, its player is kept through a disconnect.
        assertEquals(setOf(0), back.reservedPorts(saved))
    }

    @Test fun allToPlayer1CoversOnlyTheControllersNotListed() {
        val s = session("a", "b")
        assertEquals(1, s.port("b", all = true))
        assertEquals(0, s.port("c", mapOf("c" to 4), all = true))
    }

    @Test fun aPinPickedByHandMidGameWins() {
        val s = session("a", "b")
        assertEquals(2, s.repinned("b", 2).port("b"))
        assertNull(s.repinned("b", null).port("b"))
        assertTrue(SessionPins.NONE.repinned("b", 2).isEmpty())
    }
}
