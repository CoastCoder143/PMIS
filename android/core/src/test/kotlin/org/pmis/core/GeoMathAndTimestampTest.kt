package org.pmis.core

import org.junit.Assert.*
import org.junit.Test

class GeoMathAndTimestampTest {
    @Test
    fun haversineMatchesKnownSingaporeDistance() {
        // Jurong East (EW24) to Clementi (EW23) ~2.3 km
        val d = GeoMath.haversineMeters(1.33315, 103.74229, 1.31512, 103.76524)
        assertTrue("Expected ~3200 m, got $d", d in 2800.0..3600.0)
    }

    @Test
    fun cpaFindsMidpointPassage() {
        val (t, dist) = GeoMath.cpaPassageFraction(
            lat1 = 1.3000, lon1 = 103.8000,
            lat2 = 1.3000, lon2 = 103.8020,
            stnLat = 1.3000, stnLon = 103.8010
        )
        assertEquals(0.5, t, 0.02)
        assertTrue("Expected near-zero CPA distance, got $dist", dist < 2.0)
    }

    @Test
    fun monotonicDurationIgnoresWallClockJumps() {
        val d = DualTimestamp.durationSeconds(10_000_000_000L, 42_500_000_000L)
        assertNotNull(d)
        assertEquals(32.5, d!!, 1e-6)
        assertNull(DualTimestamp.durationSeconds(50L, 10L))
    }
}
