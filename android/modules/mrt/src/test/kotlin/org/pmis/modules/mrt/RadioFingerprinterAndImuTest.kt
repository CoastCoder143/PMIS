package org.pmis.modules.mrt

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.pmis.core.CellObservation
import org.pmis.core.MotionSample
import org.pmis.core.MrtEdge
import org.pmis.core.MrtLine
import org.pmis.core.MrtMembership
import org.pmis.core.MrtStation
import org.pmis.core.WifiObservation

class RadioFingerprinterAndImuTest {

    private fun sampleNetwork(): MrtNetworkGraph {
        val lines = mapOf(
            "EWL" to MrtLine("EWL", "East West Line", "SMRT", false, false, "operational"),
            "CCL" to MrtLine("CCL", "Circle Line", "SMRT", true, false, "operational")
        )
        val stations = mapOf(
            "EW26" to MrtStation("EW26", "Lakeside", "EW26", 1.3442, 103.7209, "above_ground", "operational", false),
            "EW25" to MrtStation("EW25", "Chinese Garden", "EW25", 1.3423, 103.7326, "above_ground", "operational", false),
            "EW21" to MrtStation("EW21", "Buona Vista", "EW21/CC22", 1.3072, 103.7900, "mixed_interchange", "operational", true),
            "CC23" to MrtStation("CC23", "one-north", "CC23", 1.2997, 103.7874, "underground", "operational", false)
        )
        val memberships = listOf(
            MrtMembership("EW26", "EWL", "EW26", 26, "mainline"),
            MrtMembership("EW25", "EWL", "EW25", 25, "mainline"),
            MrtMembership("EW21", "EWL", "EW21", 21, "mainline"),
            MrtMembership("EW21", "CCL", "CC22", 24, "loop"),
            MrtMembership("CC23", "CCL", "CC23", 25, "loop")
        )
        val edges = listOf(
            MrtEdge("EWL", "mainline", "reverse", "EW26", "EW25", 1300.0, 99.0),
            MrtEdge("EWL", "mainline", "forward", "EW25", "EW26", 1300.0, 279.0),
            MrtEdge("CCL", "loop", "forward", "EW21", "CC23", 890.0, 198.0),
            MrtEdge("CCL", "loop", "reverse", "CC23", "EW21", 890.0, 18.0)
        )
        return MrtNetworkGraph(lines, stations, edges, memberships)
    }

    @Test
    fun learnsStationaryApsRejectsMovingHotspotAndMatchesWithoutGps() {
        val net = sampleNetwork()
        val fp = RadioStationFingerprinter(net)
        val t0 = 100_000_000_000L
        val u0 = 1_765_000_000_000L

        // Anchor EW26 Lakeside with 2 stationary APs + 1 moving hotspot + 1 LTE cell
        fp.ingestWifi(
            listOf(
                WifiObservation(u0, t0, "aa:aa:aa:00:00:01", "Wireless@SGx", -62, 5180, 40),
                WifiObservation(u0, t0, "aa:aa:aa:00:00:02", "SMRT-EW26", -66, 2437, 20),
                WifiObservation(u0, t0, "ff:ff:ff:99:99:99", "Commuter-Router", -55, 2412, 20)
            ),
            activeLineCode = "EWL", lastStationId = null, isImuStopped = true
        )
        fp.ingestCell(
            listOf(CellObservation(u0, t0, "LTE", true, "525", "10", 123456L, 11, 4013, 3650, -95, -14, 5, -75, 0)),
            activeLineCode = "EWL", lastStationId = null, isImuStopped = true
        )
        fp.anchorStation("EW26", t0 + 1_000_000_000L)

        // Anchor EW25 Chinese Garden with the SAME moving hotspot -> should auto-flag hotspot!
        val t1 = t0 + 120_000_000_000L
        val u1 = u0 + 120_000L
        fp.ingestWifi(
            listOf(
                WifiObservation(u1, t1, "bb:bb:bb:00:00:01", "Wireless@SGx", -64, 5200, 40),
                WifiObservation(u1, t1, "ff:ff:ff:99:99:99", "Commuter-Router", -56, 2412, 20)
            ),
            activeLineCode = "EWL", lastStationId = "EW26", isImuStopped = true
        )
        fp.anchorStation("EW25", t1 + 1_000_000_000L)

        // Moving hotspot alone later MUST NOT match any station
        val t2 = t1 + 120_000_000_000L
        val u2 = u1 + 120_000L
        val hotspotOnly = fp.ingestWifi(
            listOf(WifiObservation(u2, t2, "ff:ff:ff:99:99:99", "Commuter-Router", -52, 2412, 20)),
            activeLineCode = "EWL", lastStationId = "EW25", isImuStopped = false
        )
        assertNull("Moving hotspot seen at >=2 stations must not match", hotspotOnly)

        // Later ride arrives at EW26 with 0 GPS -> matches EW26 via stationary APs + Cell!
        val t3 = t2 + 120_000_000_000L
        val u3 = u2 + 120_000L
        val match = fp.ingestWifi(
            listOf(
                WifiObservation(u3, t3, "aa:aa:aa:00:00:01", "Wireless@SGx", -63, 5180, 40),
                WifiObservation(u3, t3, "aa:aa:aa:00:00:02", "SMRT-EW26", -68, 2437, 20)
            ),
            activeLineCode = "EWL", lastStationId = "EW25", isImuStopped = true
        )
        assertNotNull(match)
        assertEquals("EW26", match!!.stationId)
        assertEquals("radio_fp_v1.0.0", match.event.algorithmVersion)
        assertEquals("radio_station_match", match.event.eventType)
        assertEquals(2, match.wifiMatchedAps)
    }

    @Test
    fun radioStationMatchTriggersUndergroundInterchangeLineSwitch() {
        val net = sampleNetwork()
        val det = GpsStationPassageDetector(net, initialLineCode = "EWL", initialBoardingStationId = "EW21")
        val events = det.onRadioStationMatch("CC23", 1_765_000_100_000L, 200_000_000_000L)
        assertEquals("CCL", det.activeLineCode)
        assertEquals("CC23", det.lastStationId)
        assertTrue(events.any { it.eventType == "line_switch" })
    }

    @Test
    fun imuV21ExcludesPreBoardingWalkingFromBaselineAndCatchesFirstStop() {
        val det = ImuStopDetector()
        val samples = mutableListOf<MotionSample>()
        val baseUtc = 1_765_000_000_000L
        val baseNs = 10_000_000_000L

        fun addSegment(startSec: Int, durSec: Int, accelMag: Float, withSteps: Boolean) {
            for (s in startSec until (startSec + durSec)) {
                if (withSteps) {
                    val stepNs = baseNs + s * 1_000_000_000L + 300_000_000L
                    samples.add(MotionSample("step_detector", baseUtc + s * 1000L + 300L, stepNs, 1f, 0f, 0f, 3))
                    samples.add(MotionSample("step_detector", baseUtc + s * 1000L + 800L, stepNs + 500_000_000L, 1f, 0f, 0f, 3))
                }
                for (k in 0 until 20) {
                    val ns = baseNs + s * 1_000_000_000L + k * 50_000_000L
                    samples.add(MotionSample("linear_acceleration", baseUtc + s * 1000L + k * 50L, ns, accelMag, 0f, 0f, 3))
                }
            }
        }

        // 90s walking on platform (1.5 m/s^2 + steps), then 60s train cruising (0.42 m/s^2),
        // then 25s station dwell (0.09 m/s^2), then 50s cruising (0.42 m/s^2)
        addSegment(0, 90, 1.50f, withSteps = true)
        addSegment(90, 60, 0.42f, withSteps = false)
        addSegment(150, 25, 0.09f, withSteps = false)
        addSegment(175, 50, 0.42f, withSteps = false)

        val events = det.processBatch(samples) + det.flush()
        val arrivals = events.filter { it.eventType == "imu_stop_arrival" }
        assertEquals(1, arrivals.size)
        assertEquals("imu_dwell_v2.1.0", arrivals.first().algorithmVersion)
    }

    @Test
    fun offlineCellTowerLookupResolvesSingaporeMcc525AndNearestMrt() {
        val net = sampleNetwork()
        val lookup = OfflineCellTowerLookup(
            records = listOf(
                OfflineCellRecord("LTE", 10, 4013, 123456L, 11, 1.3440, 103.7212, 320, 45, "EW26", 40),
                OfflineCellRecord("LTE", 1, 1008, 654321L, 242, 1.3422, 103.7325, 280, 60, "EW25", 20)
            ),
            network = net
        )
        val est = lookup.locate(
            listOf(CellObservation(1_765_000_000_000L, 10_000_000_000L, "LTE", true, "525", "10", 123456L, 11, 4013, 3650, -98, -14, 2, -78, 0))
        )
        assertNotNull(est)
        assertEquals("EW26", est!!.nearestStationId)
        assertEquals("Lakeside", est.nearestStationName)
        assertTrue(est.nearestStationDistM!! < 100.0)
    }

    @Test
    fun networkProviderFallbackWorksWhenGpsIsAbsentAndTagsProvenance() {
        val net = sampleNetwork()
        val det = GpsStationPassageDetector(net, initialLineCode = "EWL")
        val u0 = 1_765_000_000_000L
        val t0 = 50_000_000_000L
        val events = det.processSample(
            org.pmis.core.LocationSample(
                utcEpochMs = u0,
                elapsedRealtimeNs = t0,
                fixElapsedNs = t0,
                fixAgeS = 0.2,
                latitude = 1.3442,
                longitude = 103.7209,
                altitudeM = null,
                accuracyM = 45.0,
                verticalAccuracyM = null,
                speedMps = 0.0,
                speedAccuracyMps = null,
                bearingDeg = null,
                bearingAccuracyDeg = null,
                provider = "network",
                isFresh = true,
                isGnssAvailable = false
            )
        ) + det.flush()
        assertTrue(events.any { it.stationId == "EW26" && it.eventType == "coordinate_passage" && !it.gpsAvailable })
        assertTrue(events.any { it.detectionMethod.startsWith("network_provider_") })
    }
}
