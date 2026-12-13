package org.pmis.modules.mrt

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.pmis.core.CellFingerprintEntry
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
                WifiObservation(u0, t0, "2c:4f:52:00:00:01", "Wireless@SGx", -62, 5180, 40),
                WifiObservation(u0, t0, "2c:4f:52:00:00:02", "SMRT-EW26", -66, 2437, 20),
                WifiObservation(u0, t0, "00:11:22:99:99:99", "Commuter-Router", -55, 2412, 20)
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
                WifiObservation(u1, t1, "6c:ab:05:00:00:01", "Wireless@SGx", -64, 5200, 40),
                WifiObservation(u1, t1, "00:11:22:99:99:99", "Commuter-Router", -56, 2412, 20)
            ),
            activeLineCode = "EWL", lastStationId = "EW26", isImuStopped = true
        )
        fp.anchorStation("EW25", t1 + 1_000_000_000L)

        // Moving hotspot alone later MUST NOT match any station
        val t2 = t1 + 120_000_000_000L
        val u2 = u1 + 120_000L
        val hotspotOnly = fp.ingestWifi(
            listOf(WifiObservation(u2, t2, "00:11:22:99:99:99", "Commuter-Router", -52, 2412, 20)),
            activeLineCode = "EWL", lastStationId = "EW25", isImuStopped = false
        )
        assertNull("Moving hotspot seen at >=2 stations must not match", hotspotOnly)

        // Later ride arrives at EW26 with 0 GPS -> matches EW26 via stationary APs + Cell!
        val t3 = t2 + 120_000_000_000L
        val u3 = u2 + 120_000L
        val match = fp.ingestWifi(
            listOf(
                WifiObservation(u3, t3, "2c:4f:52:00:00:01", "Wireless@SGx", -63, 5180, 40),
                WifiObservation(u3, t3, "2c:4f:52:00:00:02", "SMRT-EW26", -68, 2437, 20)
            ),
            activeLineCode = "EWL", lastStationId = "EW25", isImuStopped = true
        )
        assertNotNull(match)
        assertEquals("EW26", match!!.stationId)
        assertEquals("radio_fp_v1.2.0", match.event.algorithmVersion)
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
        assertEquals("imu_dwell_v2.3.0", arrivals.first().algorithmVersion)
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

    @Test
    fun dropsInvalidNeighborCellsBeforeStoringOrMatching() {
        val net = sampleNetwork()
        val persisted = mutableListOf<CellObservation>()
        val fp = RadioStationFingerprinter(
            network = net,
            initialCellFingerprints = listOf(
                CellFingerprintEntry("LTE:000:00:ci=0", "EW26", "LTE", 5, -95.0, -90)
            ),
            onPersistCell = { _, obs -> persisted.addAll(obs) }
        )
        assertEquals(0, fp.learnedCellTowerCount)

        val u0 = 1_765_000_000_000L
        val t0 = 100_000_000_000L
        val invalidZeroCi = CellObservation(u0, t0, "LTE", false, null, null, 0L, 495, 65535, 3050, -93, null, null, -93, null)
        val invalidNullPlmn = CellObservation(u0, t0, "LTE", false, null, null, 12345L, 12, 31404, 1850, -90, null, null, -90, null)
        val invalidTac = CellObservation(u0, t0, "LTE", false, "525", "03", 12345L, 12, 65535, 1850, -90, null, null, -90, null)
        assertNull(invalidZeroCi.canonicalCellKey())
        assertNull(invalidNullPlmn.canonicalCellKey())
        assertNull(invalidTac.canonicalCellKey())
        assertFalse(CellObservation.isValidCellKey("LTE:000:00:ci=0"))

        fp.anchorStation("EW25", t0 + 1_000_000_000L)
        val match = fp.ingestCell(
            listOf(invalidZeroCi, invalidNullPlmn, invalidTac),
            activeLineCode = "EWL", lastStationId = "EW26", isImuStopped = true
        )
        assertNull(match)
        assertTrue(persisted.isEmpty())
        assertEquals(0, fp.learnedCellTowerCount)
    }

    @Test
    fun filtersHotspotsLocallyAdministeredMacsAndDashcams() {
        val net = sampleNetwork()
        val persisted = mutableListOf<WifiObservation>()
        val fp = RadioStationFingerprinter(
            network = net,
            onPersistWifi = { _, obs -> persisted.addAll(obs) }
        )
        val u0 = 1_765_000_000_000L
        val t0 = 100_000_000_000L

        val laaHotspot = WifiObservation(u0, t0, "ae:6d:ac:3b:65:5b", null, -51, 2412, 20)
        val blackvue = WifiObservation(u0, t0, "00:25:42:eb:5a:3e", "BlackVue590X-EB5A3E", -78, 2437, 20)
        val z380 = WifiObservation(u0, t0, "cc:c4:b2:bc:b4:83", "Z380Pro-bcb483", -82, 2437, 20)
        val iphone = WifiObservation(u0, t0, "00:11:22:33:44:55", "iPhone", -55, 5180, 40)
        val androidAp = WifiObservation(u0, t0, "00:11:22:33:44:66", "AndroidAP", -58, 5180, 40)
        val stationAp = WifiObservation(u0, t0, "2c:4f:52:71:3a:f0", "Wireless@SGx", -62, 5200, 40)

        fp.ingestWifi(
            listOf(laaHotspot, blackvue, z380, iphone, androidAp),
            activeLineCode = "EWL", lastStationId = null, isImuStopped = true
        )
        fp.anchorStation("EW25", t0 + 1_000_000_000L)
        assertEquals(0, fp.learnedWifiApCount)
        assertTrue(persisted.isEmpty())

        fp.ingestWifi(
            listOf(stationAp),
            activeLineCode = "EWL", lastStationId = null, isImuStopped = true
        )
        assertEquals(1, fp.learnedWifiApCount)
        assertEquals(listOf("2c:4f:52:71:3a:f0"), persisted.map { it.bssid })
    }

    @Test
    fun weightsFixedInfrastructureApsHigherThanGenericAps() {
        val net = sampleNetwork()
        val fp = RadioStationFingerprinter(net)
        val u0 = 1_765_000_000_000L
        val t0 = 100_000_000_000L

        // Anchor EW26 with two fixed-infrastructure APs
        fp.ingestWifi(
            listOf(
                WifiObservation(u0, t0, "2c:4f:52:71:3a:f0", "Wireless@SGx", -65, 5180, 40),
                WifiObservation(u0, t0, "2c:4f:52:71:24:f0", "Wireless@SGx", -65, 5220, 40)
            ),
            activeLineCode = "EWL", lastStationId = null, isImuStopped = true
        )
        fp.anchorStation("EW26", t0 + 1_000_000_000L)

        // Anchor EW25 with two generic shop routers at the exact same RSSI
        val t1 = t0 + 120_000_000_000L
        val u1 = u0 + 120_000L
        fp.ingestWifi(
            listOf(
                WifiObservation(u1, t1, "24:a4:3c:00:00:01", "Shop-Cafe-A", -65, 5180, 40),
                WifiObservation(u1, t1, "24:a4:3c:00:00:02", "Shop-Cafe-B", -65, 5220, 40)
            ),
            activeLineCode = "EWL", lastStationId = "EW26", isImuStopped = true
        )
        fp.anchorStation("EW25", t1 + 1_000_000_000L)

        val t2 = t1 + 120_000_000_000L
        val u2 = u1 + 120_000L
        val infraMatch = fp.ingestWifi(
            listOf(
                WifiObservation(u2, t2, "2c:4f:52:71:3a:f0", "Wireless@SGx", -65, 5180, 40),
                WifiObservation(u2, t2, "2c:4f:52:71:24:f0", "Wireless@SGx", -65, 5220, 40)
            ),
            activeLineCode = "EWL", lastStationId = null, isImuStopped = false
        )

        val t3 = t2 + 120_000_000_000L
        val u3 = u2 + 120_000L
        val genericMatch = fp.ingestWifi(
            listOf(
                WifiObservation(u3, t3, "24:a4:3c:00:00:01", "Shop-Cafe-A", -65, 5180, 40),
                WifiObservation(u3, t3, "24:a4:3c:00:00:02", "Shop-Cafe-B", -65, 5220, 40)
            ),
            activeLineCode = "EWL", lastStationId = null, isImuStopped = false
        )

        assertNotNull(infraMatch)
        assertNotNull(genericMatch)
        assertTrue(
            "Fixed infra Wireless@SGx score (${infraMatch!!.score}) should exceed generic AP score (${genericMatch!!.score})",
            infraMatch.score > genericMatch.score * 1.25
        )
    }

    @Test
    fun clearActiveAnchorStopsLearningAfterDeparture() {
        val net = sampleNetwork()
        val fp = RadioStationFingerprinter(net)
        val u0 = 1_765_000_000_000L
        val t0 = 100_000_000_000L

        fp.anchorStation("EW26", t0)
        fp.clearActiveAnchor()

        fp.ingestWifi(
            listOf(WifiObservation(u0 + 2_000L, t0 + 2_000_000_000L, "2c:4f:52:71:3a:f0", "Wireless@SGx", -65, 5180, 40)),
            activeLineCode = "EWL", lastStationId = "EW26", isImuStopped = false
        )
        assertEquals(0, fp.learnedWifiApCount)
    }

    @Test
    fun gpsV14Captures116mPlatformAndBlocksMultipathDepartureBlip() {
        val net = sampleNetwork()
        val det = GpsStationPassageDetector(net, initialLineCode = "EWL")
        val events = mutableListOf<org.pmis.core.DetectedStationEvent>()
        var tNs = 50_000_000_000L
        var utc = 1_765_000_000_000L
        // ~116 m north of EW26 (1.3442 + 0.00104 deg ≈ 115.6 m)
        val lat116m = 1.3442 + 0.00104
        val lon = 103.7209

        fun pushFix(spd: Double, acc: Double = 5.0, lat: Double = lat116m) {
            events += det.processSample(
                org.pmis.core.LocationSample(
                    utcEpochMs = utc, elapsedRealtimeNs = tNs, fixElapsedNs = tNs, fixAgeS = 0.1,
                    latitude = lat, longitude = lon, altitudeM = 15.0, accuracyM = acc,
                    verticalAccuracyM = 4.0, speedMps = spd, speedAccuracyMps = 0.3,
                    bearingDeg = 99.0, bearingAccuracyDeg = 5.0, provider = "gps",
                    isFresh = true, isGnssAvailable = true
                )
            )
            tNs += 1_000_000_000L
            utc += 1000L
        }

        // 10 s stopped -> 2-fix canopy multipath spike (4.5 m/s) -> 10 s still stopped -> 3+ real departure fixes
        repeat(10) { pushFix(0.0) }
        pushFix(4.5, acc = 5.0)
        pushFix(3.2, acc = 5.0)
        repeat(10) { pushFix(0.0) }
        val expectedDepNs = tNs
        pushFix(2.1, acc = 5.0)
        pushFix(4.0, acc = 5.0)
        pushFix(6.5, acc = 5.0)
        events += det.flush()

        assertTrue(events.any { it.stationId == "EW26" && it.eventType == "station_arrival" })
        val deps = events.filter { it.stationId == "EW26" && it.eventType == "station_departure" }
        assertEquals(1, deps.size)
        assertEquals(expectedDepNs, deps.first().eventElapsedNs)
        assertEquals("gps_passage_v1.5.0", deps.first().algorithmVersion)
    }

    @Test
    fun imuV22HoldsAcrossGyroHandlingAndCutsDepartureOnMagTractionSurge() {
        val det = ImuStopDetector()
        val samples = mutableListOf<MotionSample>()
        val baseUtc = 1_765_000_000_000L
        val baseNs = 10_000_000_000L

        fun addSec(sec: Int, linMag: Float, gyroMag: Float, magAmp: Float) {
            for (k in 0 until 20) {
                val ns = baseNs + sec * 1_000_000_000L + k * 50_000_000L
                val utc = baseUtc + sec * 1000L + k * 50L
                val magVal = if (k % 2 == 0) 45f - magAmp else 45f + magAmp
                samples += MotionSample("linear_acceleration", utc, ns, linMag, 0f, 0f, 3)
                samples += MotionSample("gyroscope", utc, ns, gyroMag, 0f, 0f, 3)
                samples += MotionSample("magnetometer", utc, ns, magVal, 0f, 0f, 3)
            }
        }

        // 50 s cruise -> 14 s quiet -> 12 s phone handling (gyro=0.8, low mag) -> 14 s quiet ->
        // magnetometer traction surge (std=25 uT) while accel stays smooth (0.18) -> 45 s cruise
        for (s in 0 until 50) addSec(s, 0.45f, 0.05f, 1.5f)
        for (s in 50 until 64) addSec(s, 0.12f, 0.03f, 0.8f)
        for (s in 64 until 76) addSec(s, 0.90f, 0.80f, 0.9f)
        for (s in 76 until 90) addSec(s, 0.12f, 0.03f, 0.8f)
        for (s in 90 until 95) addSec(s, 0.18f, 0.05f, 25.0f)
        for (s in 95 until 140) addSec(s, 0.45f, 0.05f, 2.0f)

        val events = det.processBatch(samples) + det.flush()
        val arr = events.filter { it.eventType == "imu_stop_arrival" }
        val dep = events.filter { it.eventType == "imu_stop_departure" }
        assertEquals(1, arr.size)
        assertEquals(1, dep.size)
        val durS = (dep.first().eventElapsedNs - arr.first().eventElapsedNs) / 1e9
        assertTrue("Expected single merged stop ~40s across handling, got $durS", durS in 35.0..45.0)
    }

    @Test
    fun gpsV15PreventsFalseUnexpectedStopDuringColdStartZeroSpeedDisplacement() {
        val net = sampleNetwork()
        val det = GpsStationPassageDetector(net, initialLineCode = "EWL")
        val events = mutableListOf<org.pmis.core.DetectedStationEvent>()
        var tNs = 50_000_000_000L
        var utc = 1_765_000_000_000L
        // >250 m from EW26, moving ~14 m/s while GPS falsely reports speedMps=0.0
        for (i in 0 until 18) {
            events += det.processSample(
                org.pmis.core.LocationSample(
                    utcEpochMs = utc, elapsedRealtimeNs = tNs, fixElapsedNs = tNs, fixAgeS = 0.1,
                    latitude = 1.3442, longitude = 103.7235 + i * 0.000125, altitudeM = 15.0, accuracyM = 6.5,
                    verticalAccuracyM = 4.0, speedMps = 0.0, speedAccuracyMps = 0.3,
                    bearingDeg = 90.0, bearingAccuracyDeg = 5.0, provider = "gps",
                    isFresh = true, isGnssAvailable = true
                )
            )
            tNs += 1_000_000_000L
            utc += 1000L
        }
        events += det.flush()
        assertFalse(events.any { it.eventType == "unexpected_stop" })
    }

    @Test
    fun radioV12LearnsAcross31sScanCadenceAndSuppressesPostDepartureDuplicate() {
        val net = sampleNetwork()
        val fp = RadioStationFingerprinter(net)
        val u0 = 1_765_000_000_000L
        val t0 = 100_000_000_000L

        // Scan happened 16 s BEFORE manual confirm (outside old 10 s lookback, inside new 25 s lookback)
        fp.ingestWifi(
            listOf(
                WifiObservation(u0, t0, "2c:4f:52:88:00:01", "Wireless@SGx", -62, 5180, 40),
                WifiObservation(u0, t0, "2c:4f:52:88:00:02", "Wireless@SGx", -65, 5220, 40)
            ),
            activeLineCode = "EWL", lastStationId = null, isImuStopped = true
        )
        fp.anchorStation("EW26", t0 + 16_000_000_000L)
        assertEquals(2, fp.learnedWifiApCount)

        // Match at t2, then 50 s later (inside 120 s cooldown) -> second must be suppressed
        val t2 = t0 + 180_000_000_000L
        val u2 = u0 + 180_000L
        val hit1 = fp.ingestWifi(
            listOf(
                WifiObservation(u2, t2, "2c:4f:52:88:00:01", "Wireless@SGx", -63, 5180, 40),
                WifiObservation(u2, t2, "2c:4f:52:88:00:02", "Wireless@SGx", -66, 5220, 40)
            ),
            activeLineCode = "EWL", lastStationId = "EW25", isImuStopped = true
        )
        assertNotNull(hit1)

        val t3 = t2 + 50_000_000_000L
        val u3 = u2 + 50_000L
        val hitDup = fp.ingestWifi(
            listOf(
                WifiObservation(u3, t3, "2c:4f:52:88:00:01", "Wireless@SGx", -72, 5180, 40),
                WifiObservation(u3, t3, "2c:4f:52:88:00:02", "Wireless@SGx", -74, 5220, 40)
            ),
            activeLineCode = "EWL", lastStationId = "EW26", isImuStopped = false
        )
        assertNull("Post-departure duplicate within 120 s cooldown must be suppressed", hitDup)
    }

    @Test
    fun imuV23HoldsAcrossQuietMagBoardingVibrationAndExitsOnMagSurge() {
        val det = ImuStopDetector()
        val samples = mutableListOf<MotionSample>()
        val baseUtc = 1_765_000_000_000L
        val baseNs = 10_000_000_000L

        fun addSec(sec: Int, linMag: Float, magAmp: Float) {
            for (k in 0 until 20) {
                val ns = baseNs + sec * 1_000_000_000L + k * 50_000_000L
                val utc = baseUtc + sec * 1000L + k * 50L
                val magVal = if (k % 2 == 0) 45f - magAmp else 45f + magAmp
                samples += MotionSample("linear_acceleration", utc, ns, linMag, 0f, 0f, 3)
                samples += MotionSample("gyroscope", utc, ns, 0.05f, 0f, 0f, 3)
                samples += MotionSample("magnetometer", utc, ns, magVal, 0f, 0f, 3)
            }
        }

        // 50 s cruise -> 16 s quiet -> 10 s boarding vibration (0.36 m/s^2, quiet mag=1.2 uT) -> 16 s quiet -> 45 s cruise
        for (s in 0 until 50) addSec(s, 0.45f, 3.0f)
        for (s in 50 until 66) addSec(s, 0.12f, 0.8f)
        for (s in 66 until 76) addSec(s, 0.36f, 1.2f)
        for (s in 76 until 92) addSec(s, 0.12f, 0.8f)
        for (s in 92 until 137) addSec(s, 0.45f, 3.5f)

        val events = det.processBatch(samples) + det.flush()
        val arr = events.filter { it.eventType == "imu_stop_arrival" }
        val dep = events.filter { it.eventType == "imu_stop_departure" }
        assertEquals(1, arr.size)
        assertEquals(1, dep.size)
        val durS = (dep.first().eventElapsedNs - arr.first().eventElapsedNs) / 1e9
        assertTrue("Expected single merged stop >=38s across quiet-mag vibration, got $durS", durS >= 38.0)
    }

    @Test
    fun imuMlModelLoadsJsonAndScoresStopVsMove() {
        val candidates = listOf(
            java.io.File("../../app/src/main/assets/imu_stop_gbdt_v1.json"),
            java.io.File("android/app/src/main/assets/imu_stop_gbdt_v1.json"),
            java.io.File("app/src/main/assets/imu_stop_gbdt_v1.json")
        )
        val modelFile = candidates.firstOrNull { it.exists() }
        assertNotNull("Expected imu_stop_gbdt_v1.json in assets", modelFile)
        val model = ImuStopMlModel.fromJson(modelFile!!.readText(Charsets.UTF_8))
        assertEquals("imu_ml_gbdt_v1.1.0", model.modelVersion)
        assertEquals(18, model.featureNames.size)

        val det = ImuStopDetector(mlModel = model)
        val samples = mutableListOf<MotionSample>()
        val baseUtc = 1_765_000_000_000L
        val baseNs = 10_000_000_000L

        fun addSec(sec: Int, linMag: Float, magAmp: Float) {
            for (k in 0 until 20) {
                val ns = baseNs + sec * 1_000_000_000L + k * 50_000_000L
                val utc = baseUtc + sec * 1000L + k * 50L
                val magVal = if (k % 2 == 0) 45f - magAmp else 45f + magAmp
                samples += MotionSample("linear_acceleration", utc, ns, linMag, 0f, 0f, 3)
                samples += MotionSample("gyroscope", utc, ns, 0.04f, 0f, 0f, 3)
                samples += MotionSample("magnetometer", utc, ns, magVal, 0f, 0f, 3)
            }
        }

        for (s in 0 until 60) addSec(s, 0.48f, 4.0f)
        for (s in 60 until 88) addSec(s, 0.11f, 0.7f)
        for (s in 88 until 138) addSec(s, 0.48f, 4.0f)

        val events = det.processBatch(samples) + det.flush()
        val arr = events.filter { it.eventType == "imu_stop_arrival" }
        val dep = events.filter { it.eventType == "imu_stop_departure" }
        assertEquals(1, arr.size)
        assertEquals(1, dep.size)
        assertEquals("imu_ml_gbdt_v1.1.0", arr.first().algorithmVersion)
        assertEquals("imu_ml_gbdt_hysteresis", arr.first().detectionMethod)
    }

    @Test
    fun liveImuSummaryClassifies3dMagneticTractionStates() {
        val det = ImuStopDetector()
        val baseUtc = 1_765_000_000_000L
        val baseNs = 10_000_000_000L

        fun feedSec(sec: Int, sampleGen: (Int) -> Triple<Float, Float, Float>) {
            val batch = mutableListOf<MotionSample>()
            for (k in 0 until 20) {
                val ns = baseNs + sec * 1_000_000_000L + k * 50_000_000L
                val utc = baseUtc + sec * 1000L + k * 50L
                val (mx, my, mz) = sampleGen(k)
                batch += MotionSample("magnetometer", utc, ns, mx, my, mz, 3)
                batch += MotionSample("linear_acceleration", utc, ns, 0.10f, 0.0f, 0.0f, 3)
                batch += MotionSample("gyroscope", utc, ns, 0.03f, 0.0f, 0.0f, 3)
            }
            det.processBatch(batch)
        }

        // Sec 0..1: quiet station idle -> Idle
        feedSec(0) { k -> Triple(45f + (if (k % 2 == 0) 0.2f else -0.2f), 0f, 0f) }
        feedSec(1) { k -> Triple(45f + (if (k % 2 == 0) 0.2f else -0.2f), 0f, 0f) }
        feedSec(2) { k -> Triple(45f + (if (k % 2 == 0) 0.2f else -0.2f), 0f, 0f) }
        assertEquals("Idle", det.liveSummary.magTractionLabel)

        // Sec 3 (triggers completion of Sec 2): wait, feed Sec 3 with constant-norm 3D swing (|B|=45 constant, 3D std ~5.2 uT)
        feedSec(3) { k ->
            if (k % 2 == 0) Triple(45.0f, 0.0f, 0.0f) else Triple(43.8f, 10.32f, 0.0f)
        }
        // Trigger completion of Sec 3 by feeding start of Sec 4
        feedSec(4) { k ->
            if (k % 2 == 0) Triple(45.0f, 0.0f, 0.0f) else Triple(43.8f, 10.32f, 0.0f)
        }
        assertTrue(det.liveSummary.magStdUt < 0.5)
        assertTrue("Expected 3D vec std >= 3.0, got ${det.liveSummary.magVecStdUt}", det.liveSummary.magVecStdUt >= 3.0)
        assertEquals("Cruising", det.liveSummary.magTractionLabel)

        // Strong 1 s shift Delta >= 12 uT -> Traction Surge
        feedSec(5) { _ -> Triple(62.0f, 0.0f, 0.0f) }
        feedSec(6) { _ -> Triple(62.0f, 0.0f, 0.0f) }
        assertTrue("Expected delta >= 12 uT, got ${det.liveSummary.magDeltaUt}", det.liveSummary.magDeltaUt >= 12.0)
        assertEquals("Traction Surge", det.liveSummary.magTractionLabel)
    }

    @Test
    fun activeCollectionAdvisorFlagsOnlyUnderMappedStations() {
        val net = sampleNetwork()
        val advisor = ActiveCollectionAdvisor(net, minWifiApsPerStation = 3)
        val apCounts = mapOf("EW26" to 6, "EW25" to 2, "EW21" to 4)

        val quietAdvice = advisor.evaluate("EWL", "EW26") { apCounts[it] ?: 0 }
        assertEquals(2, quietAdvice.mappedStations)
        assertEquals(3, quietAdvice.totalLineStations)
        assertFalse(quietAdvice.nextStationNeedsData)
        assertNull(quietAdvice.promptMessage)
        assertEquals(listOf("EW25"), quietAdvice.underMappedPreview)

        val needAdvice = advisor.evaluate("EWL", "EW25") { apCounts[it] ?: 0 }
        assertTrue(needAdvice.nextStationNeedsData)
        assertEquals("EW25", needAdvice.targetStationId)
        assertTrue(needAdvice.promptMessage!!.contains("Chinese Garden"))
    }

    @Test
    fun activeCollectionAdvisorMarksWifiDeadStationMappedViaCellFallback() {
        val net = sampleNetwork()
        val advisor = ActiveCollectionAdvisor(net, minWifiApsPerStation = 3, minCellTowersFallback = 2, minCellSamplesFallback = 2)
        val apCounts = mapOf("EW26" to 6, "EW25" to 0, "EW21" to 4)
        val cellCounts = mapOf("EW25" to 2)
        val cellMaxSamples = mapOf("EW25" to 3)

        val advice = advisor.evaluate(
            activeLineCode = "EWL",
            currentOrNextStationId = "EW25",
            apCountLookup = { apCounts[it] ?: 0 },
            cellTowerLookup = { cellCounts[it] ?: 0 },
            cellMaxSamplesLookup = { cellMaxSamples[it] ?: 0 }
        )
        assertEquals(3, advice.mappedStations)
        assertFalse(advice.nextStationNeedsData)
        assertNull(advice.promptMessage)
        assertTrue(advice.underMappedPreview.isEmpty())
    }

    @Test
    fun pedometerAutoSwitches2LineInterchangeButPreserves3LineHub() {
        val lines = mapOf(
            "EWL" to MrtLine("EWL", "East West Line", "SMRT", false, false, "operational"),
            "CCL" to MrtLine("CCL", "Circle Line", "SMRT", true, false, "operational"),
            "NEL" to MrtLine("NEL", "North East Line", "SBS Transit", true, false, "operational"),
            "TEL" to MrtLine("TEL", "Thomson-East Coast Line", "SMRT", true, false, "operational")
        )
        val stations = mapOf(
            "EW21" to MrtStation("EW21", "Buona Vista", "EW21/CC22", 1.3072, 103.7900, "mixed_interchange", "operational", true),
            "EW16" to MrtStation("EW16", "Outram Park", "EW16/NE3/TE17", 1.2802, 103.8394, "underground", "operational", true)
        )
        val memberships = listOf(
            MrtMembership("EW21", "EWL", "EW21", 21, "mainline"),
            MrtMembership("EW21", "CCL", "CC22", 24, "loop"),
            MrtMembership("EW16", "EWL", "EW16", 16, "mainline"),
            MrtMembership("EW16", "NEL", "NE3", 3, "mainline"),
            MrtMembership("EW16", "TEL", "TE17", 17, "mainline")
        )
        val net = MrtNetworkGraph(lines, stations, emptyList(), memberships)

        // 2-line interchange (EW21: EWL + CCL) -> 50 steps below threshold keeps EWL; 65 steps auto-switches EWL -> CCL
        val det2 = GpsStationPassageDetector(net, initialLineCode = "EWL", initialBoardingStationId = "EW21")
        assertTrue(det2.onInterchangeWalkSteps(50, 1_765_000_000_000L, 100_000_000_000L).isEmpty())
        assertEquals("EWL", det2.activeLineCode)

        val swEvents = det2.onInterchangeWalkSteps(65, 1_765_000_050_000L, 150_000_000_000L)
        assertEquals(1, swEvents.size)
        assertEquals("line_switch", swEvents.first().eventType)
        assertEquals("pedometer_2line_interchange_switch", swEvents.first().detectionMethod)
        assertEquals("CCL", det2.activeLineCode)

        // 3-line hub (EW16: EWL + NEL + TEL) -> stays on EWL regardless of walking step count
        val det3 = GpsStationPassageDetector(net, initialLineCode = "EWL", initialBoardingStationId = "EW16")
        assertTrue(det3.onInterchangeWalkSteps(120, 1_765_000_050_000L, 150_000_000_000L).isEmpty())
        assertEquals("EWL", det3.activeLineCode)
    }

    @Test
    fun imuMlEdgeSnapperTightensEarlyBrakingAndLateLaunchEdges() {
        val candidates = listOf(
            java.io.File("../../app/src/main/assets/imu_stop_gbdt_v1.json"),
            java.io.File("android/app/src/main/assets/imu_stop_gbdt_v1.json"),
            java.io.File("app/src/main/assets/imu_stop_gbdt_v1.json")
        )
        val model = ImuStopMlModel.fromJson(candidates.first { it.exists() }.readText(Charsets.UTF_8))
        val det = ImuStopDetector(mlModel = model)
        val samples = mutableListOf<MotionSample>()
        val baseUtc = 1_765_000_000_000L
        val baseNs = 10_000_000_000L

        fun addSec(sec: Int, linMag: Float, magAmp: Float, baseField: Float = 45f) {
            for (k in 0 until 20) {
                val ns = baseNs + sec * 1_000_000_000L + k * 50_000_000L
                val utc = baseUtc + sec * 1000L + k * 50L
                val magVal = if (k % 2 == 0) baseField - magAmp else baseField + magAmp
                samples += MotionSample("linear_acceleration", utc, ns, linMag, 0f, 0f, 3)
                samples += MotionSample("gyroscope", utc, ns, 0.03f, 0f, 0f, 3)
                samples += MotionSample("magnetometer", utc, ns, magVal, 0f, 0f, 3)
            }
        }

        // 50 s cruise -> 6 s smooth coast with braking field shift (dM=10 uT, low accel) -> 22 s true quiet stop ->
        // 4 s quiet accel + traction spike (magAmp=5 uT) -> 45 s cruise
        for (s in 0 until 50) addSec(s, 0.45f, 3.5f)
        for (s in 50 until 56) addSec(s, 0.09f, 4.0f, baseField = if (s % 2 == 0) 45f else 56f)
        for (s in 56 until 78) addSec(s, 0.09f, 0.6f, baseField = 45f)
        for (s in 78 until 82) addSec(s, 0.28f, 4.5f, baseField = 45f)
        for (s in 82 until 127) addSec(s, 0.48f, 4.0f, baseField = 45f)

        val events = det.processBatch(samples) + det.flush()
        val arr = events.first { it.eventType == "imu_stop_arrival" }
        val dep = events.first { it.eventType == "imu_stop_departure" }
        val arrS = (arr.eventElapsedNs - baseNs) / 1e9
        val depS = (dep.eventElapsedNs - baseNs) / 1e9
        assertTrue("Expected onset snapped past braking (arrS >= 53), got $arrS", arrS >= 53.0)
        assertTrue("Expected departure before full cruise (depS <= 83), got $depS", depS <= 83.0)
    }

    @Test
    fun imuMlHoldsStopAcrossBriefGyroPhoneCheckAndResetsTrainBaseline() {
        val candidates = listOf(
            java.io.File("../../app/src/main/assets/imu_stop_gbdt_v1.json"),
            java.io.File("android/app/src/main/assets/imu_stop_gbdt_v1.json"),
            java.io.File("app/src/main/assets/imu_stop_gbdt_v1.json")
        )
        val model = ImuStopMlModel.fromJson(candidates.first { it.exists() }.readText(Charsets.UTF_8))
        val det = ImuStopDetector(mlModel = model)
        val samples = mutableListOf<MotionSample>()
        val baseUtc = 1_765_000_000_000L
        val baseNs = 10_000_000_000L

        fun addSec(sec: Int, linMag: Float, magAmp: Float, gyro: Float = 0.04f) {
            for (k in 0 until 20) {
                val ns = baseNs + sec * 1_000_000_000L + k * 50_000_000L
                val utc = baseUtc + sec * 1000L + k * 50L
                val magVal = if (k % 2 == 0) 45f - magAmp else 45f + magAmp
                samples += MotionSample("linear_acceleration", utc, ns, linMag, 0f, 0f, 3)
                samples += MotionSample("gyroscope", utc, ns, gyro, 0f, 0f, 3)
                samples += MotionSample("magnetometer", utc, ns, magVal, 0f, 0f, 3)
            }
        }

        // 50 s cruise -> 8 s quiet stop -> 5 s phone check (gyro=0.65, motor idle 0.7 uT) -> 18 s quiet stop -> 45 s cruise
        for (s in 0 until 50) addSec(s, 0.48f, 4.0f)
        for (s in 50 until 58) addSec(s, 0.11f, 0.7f)
        for (s in 58 until 63) addSec(s, 0.46f, 0.7f, gyro = 0.65f)
        for (s in 63 until 81) addSec(s, 0.11f, 0.7f)
        for (s in 81 until 126) addSec(s, 0.48f, 4.0f)

        val events = det.processBatch(samples) + det.flush()
        val arr = events.filter { it.eventType == "imu_stop_arrival" }
        val dep = events.filter { it.eventType == "imu_stop_departure" }
        assertEquals(1, arr.size)
        assertEquals(1, dep.size)
        val durS = (dep.first().eventElapsedNs - arr.first().eventElapsedNs) / 1e9
        assertTrue("Expected single merged stop >=25s across phone check, got $durS", durS >= 25.0)
        det.resetTrainBaseline()
    }
}
