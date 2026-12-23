package com.armsx2.config

import org.junit.Assert.assertEquals
import org.junit.Test

class GameDefaultsDnsTest {
    @Test
    fun fatPrincessUsesTheCommunityServerOnTheStockDns() {
        for (serial in listOf("NPUA80139", "NPEA00111", "NPHA80066", "NPJA00048", " npua80139 "))
            for (dns in listOf("8.8.8.8", ""))
                assertEquals("$serial $dns", "185.194.142.4", GameDefaults.withTitleDns(dns, serial))
    }

    @Test
    fun aServerTheUserPickedWins() {
        assertEquals("1.1.1.1", GameDefaults.withTitleDns("1.1.1.1", "NPUA80139"))
    }

    @Test
    fun otherTitlesKeepTheUsersServer() {
        for (serial in listOf("BLUS30443", "", null))
            assertEquals("8.8.8.8", GameDefaults.withTitleDns("8.8.8.8", serial))
    }

    @Test
    fun theStockServerIsTheSettingsDefault() {
        assertEquals("185.194.142.4", GameDefaults.withTitleDns(Settings().ps3.dnsAddress, "NPUA80139"))
    }
}
