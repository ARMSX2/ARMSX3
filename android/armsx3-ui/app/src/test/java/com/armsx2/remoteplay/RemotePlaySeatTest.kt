package com.armsx2.remoteplay

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test

class RemotePlaySeatTest {
    @Test
    fun seatSurvivesTheTrip() {
        for (player in 2..4) for (players in 2..4) {
            val seat = RemotePlayProtocol.decodeSeat(RemotePlayProtocol.encodeSeat(RemotePlayProtocol.Seat(player, players)))!!
            assertEquals(player, seat.player)
            assertEquals(players, seat.players)
        }
    }

    @Test
    fun otherPacketsAreNotSeats() {
        assertNull(RemotePlayProtocol.decodeSeat(RemotePlayProtocol.encodeWaiting()))
        assertNull(RemotePlayProtocol.decodeSeat(RemotePlayProtocol.encodeSeat(RemotePlayProtocol.Seat(1, 9))))
        val seat = RemotePlayProtocol.encodeSeat(RemotePlayProtocol.Seat(3, 4))
        assertFalse(RemotePlayProtocol.isWaiting(seat))
        assertFalse(RemotePlayProtocol.isBye(seat))
        assertNull(RemotePlayProtocol.decodeRumble(seat))
    }

    @Test
    fun bitrateIsSharedOut() {
        val online = RemotePlayProtocol.ONLINE_BITRATE
        assertEquals(listOf(12_000_000, 9_000_000, 8_000_000), (1..3).map { online.sharedBy(it).max })
        val wifi = RemotePlayProtocol.WIFI_BITRATE.sharedBy(3)
        assertEquals(wifi.max, wifi.min)
    }
}
