package com.armsx2

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Who is offered the newest ARMSX2 Turnip after an app update, and whether it reads as an update.
 *  Ported from ARMSX2 (bmdhacks, 9068051d4d). */
class DriverUpdateOfferTest {
    private fun pack(id: String, source: String) = CustomDriver.RemoteDriver(
        id = id, releaseName = "", assetName = "$id.zip", tagName = "", publishedAt = "",
        assetUrl = "", sizeBytes = 0, source = source,
    )

    private val turnipLabel = "bmdhacks · ARMSX2 Turnip"
    private val newestTurnip = pack("armsx2turnip-axfl3-008-armsx2-turnip-axfl3-008-android", turnipLabel)

    @Test
    fun dueOncePerVersion() {
        assertTrue(DriverUpdateOffer.due(settledVersion = 0, versionCode = 126))
        assertTrue(DriverUpdateOffer.due(settledVersion = 125, versionCode = 126))
        assertFalse(DriverUpdateOffer.due(settledVersion = 126, versionCode = 126))
    }

    @Test
    fun offeredToAnyoneNotOnTheNewestRelease() {
        assertTrue(DriverUpdateOffer.offers("", newestTurnip))
        assertTrue(DriverUpdateOffer.offers("armsx2turnip-axfl3-003-armsx2-turnip-axfl3-003-android", newestTurnip))
        assertTrue(DriverUpdateOffer.offers("v25.0.0-turnip_v25", newestTurnip))
        assertTrue(DriverUpdateOffer.offers("local-turnip.zip", newestTurnip))
    }

    @Test
    fun notOfferedOnTheNewestReleaseOrWithoutOne() {
        assertFalse(DriverUpdateOffer.offers(newestTurnip.id, newestTurnip))
        assertFalse(DriverUpdateOffer.offers("", null))
    }

    @Test
    fun anOlderReleaseOfTheDriverIsAnUpdate() {
        assertTrue(CustomDriver.isFromSource("armsx2turnip-axfl1-011-armsx2-turnip", turnipLabel))
    }

    @Test
    fun anotherDriverIsNotAnUpdate() {
        assertFalse(CustomDriver.isFromSource("v25.0.0-turnip_v25", turnipLabel))
        assertFalse(CustomDriver.isFromSource("purpleturnip-v1-turnip", turnipLabel))
        assertFalse(CustomDriver.isFromSource("armsx2turnip-axfl1-011", "no such source"))
    }

    @Test
    fun offeredOnAdreno6xx7xxAndTheListed8xxParts() {
        for (r in listOf("Adreno (TM) 630", "Adreno (TM) 640", "Adreno (TM) 650", "Adreno (TM) 740",
            "Adreno (TM) 750", "Adreno (TM) 810", "Adreno (TM) 812", "Adreno (TM) 825", "Adreno (TM) 830", "Adreno (TM) 831", "Adreno (TM) 845",
            "Adreno (TM) A12")) {
            assertEquals(r, turnipLabel, CustomDriver.offerLabel(r, ""))
        }
    }

    @Test
    fun notOfferedElsewhere() {
        for (r in listOf("Adreno (TM) 540", "Adreno (TM) 815", "Adreno (TM) 6100", "Mali-G715-Immortalis MC11",
            "Mali-G57 MC2", "Samsung Xclipse 940", "PowerVR B-Series BXM-8-256", null)) {
            assertNull(r.toString(), CustomDriver.offerLabel(r, ""))
        }
    }

    private val maliLabel = "bmdhacks · MaliSX2"
    private val oldMali = "malisx2-v0.7.2-malisx2-0.7.2-abc123"
    private val newMali = "malisx2-v0.7.3-malisx2-0.7.3-f9d671ef62"

    @Test
    fun maliSX2IsOfferedOnlyToPlayersOnIt() {
        assertEquals(maliLabel, CustomDriver.offerLabel("Mali-G57 MC2", oldMali))
        assertNull(CustomDriver.offerLabel("Mali-G57 MC2", ""))
        assertNull(CustomDriver.offerLabel("Mali-G57 MC2", "local-malisx2.zip"))
        assertNull(CustomDriver.offerLabel("Mali-G925 MC12", oldMali))
        assertEquals(turnipLabel, CustomDriver.offerLabel("Adreno (TM) 740", oldMali))
        assertTrue(DriverUpdateOffer.offers(oldMali, pack(newMali, maliLabel)))
        assertFalse(DriverUpdateOffer.offers(newMali, pack(newMali, maliLabel)))
        assertTrue(CustomDriver.isFromSource(oldMali, maliLabel))
    }

    @Test
    fun anOlderReleaseIsNeverOffered() {
        val eleven = "armsx2turnip-axfl3-011-turnip-axfl3-011-android"
        val ten = "armsx2turnip-axfl3-010-turnip-axfl3-010-android"
        assertFalse(DriverUpdateOffer.offers(eleven, pack(ten, turnipLabel)))
        assertTrue(DriverUpdateOffer.offers(ten, pack(eleven, turnipLabel)))
        assertTrue(DriverUpdateOffer.offers("armsx2turnip-axfl1-011-armsx2-turnip", pack(ten, turnipLabel)))
        assertFalse(DriverUpdateOffer.offers(newMali, pack(oldMali, maliLabel)))
        assertTrue(DriverUpdateOffer.offers("malisx2-v0.7.9-a", pack("malisx2-v0.7.10-b", maliLabel)))
    }

    @Test
    fun theOfferNamesTheDriver() {
        assertEquals("ARMSX2 Turnip", CustomDriver.offerName(turnipLabel))
        assertEquals("MaliSX2", CustomDriver.offerName(maliLabel))
    }
}
