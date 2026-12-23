package com.armsx2

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class GpuInfoRecommendationTest {
    // The card above the driver list names MaliSX2 on exactly the Mali parts the list offers it for.
    @Test
    fun supportedMaliIsRecommendedMaliSX2() {
        for (r in listOf(
            "Mali-G57 MC2", "Mali-G57", "Mali-G78AE MC20", "Mali-G310 MC1", "Mali-G610 MC4", "Mali-G710 MC10",
            "Mali-G615 MC6", "Mali-G715-Immortalis MC11", "Mali-G720 MC7", "Mali-G52 MC2", "Mali-G76 MC4",
        ))
            assertEquals(r, "bmdhacks · MaliSX2", GpuInfo.recommendation(r)?.sourceLabel)
    }

    @Test
    fun unsupportedGpusGetNoMaliRecommendation() {
        for (r in listOf(null, "", "Mali", "Mali-G71 MP20", "Mali-G72 MP12", "Mali-G925-Immortalis MC12", "Mali-T880 MP12",
            "PowerVR B-Series BXM-8-256", "Xclipse 940"))
            assertNull(r.toString(), GpuInfo.recommendation(r))
    }

    // ARMSX2 Turnip on every Adreno it is built for, the same parts the built-in driver applies to.
    @Test
    fun supportedAdrenoIsRecommendedArmsx2Turnip() {
        for (r in listOf("Adreno (TM) 830", "Adreno (TM) 840", "Adreno (TM) 740", "Adreno (TM) 750", "Adreno (TM) 650"))
            assertEquals(r, "bmdhacks · ARMSX2 Turnip", GpuInfo.recommendation(r)?.sourceLabel)
    }

    @Test
    fun otherAdrenoKeepsItsTurnipSource() {
        assertEquals("StevenMXZ · Adreno-Tools", GpuInfo.recommendation("Adreno (TM) 899")?.sourceLabel)
        assertEquals("AdrenoToolsDrivers", GpuInfo.recommendation("Adreno (TM) 540")?.sourceLabel)
    }
}
