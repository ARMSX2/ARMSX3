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

    @Test
    fun homeAddresses() {
        for (home in listOf("192.168.1.20", "10.0.0.7", "172.16.4.2", "172.31.0.1")) assertEquals(home, true, HostRtcSampler.isPrivate(home))
        for (away in listOf("172.32.0.1", "8.8.8.8", "110.0.0.7", "192.169.1.1", "10.example.com", "", null)) assertEquals(away, false, HostRtcSampler.isPrivate(away))
    }

    @Test
    fun oneHome() {
        fun sdp(vararg candidates: String) = "v=0\r\n" + candidates.joinToString("") { "a=candidate:1 1 udp 1 $it\r\n" }
        val host = sdp("192.168.1.2 50000 typ host", "203.0.113.5 50000 typ srflx raddr 192.168.1.2 rport 50000")
        assertEquals(true, HostRtcSampler.maybeSameHome(host, sdp("ab-cd.local 6000 typ host", "203.0.113.5 6000 typ srflx raddr 0.0.0.0 rport 0")))
        assertEquals(false, HostRtcSampler.maybeSameHome(host, sdp("192.168.1.2 6000 typ host", "203.0.113.9 6000 typ srflx raddr 0.0.0.0 rport 0")))
        assertEquals(true, HostRtcSampler.maybeSameHome(host, sdp("ab-cd.local 6000 typ host")))
        assertEquals(false, HostRtcSampler.maybeSameHome("", sdp("203.0.113.9 6000 typ srflx raddr 0.0.0.0 rport 0")))
    }
}
