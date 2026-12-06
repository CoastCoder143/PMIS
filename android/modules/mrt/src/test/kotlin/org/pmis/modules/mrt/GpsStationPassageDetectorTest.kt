package org.pmis.modules.mrt

import org.junit.Assert.*
import org.junit.Test
import org.pmis.core.*

class GpsStationPassageDetectorTest {
    private fun sampleNetwork(): MrtNetworkGraph {
        val ewl = MrtLine("EWL", "East West Line", "SMRT Trains", false, true, "operational")
        val ew24 = MrtStation("EW24", "Jurong East", "EW24/NS1", 1.33315, 103.74229, "above_ground", "operational", true)
        val ew23 = MrtStation("EW23", "Clementi", "EW23", 1.31512, 103.76524, "above_ground", "operational", false)
        val edges = listOf(
            MrtEdge("EWL", "mainline", "reverse", "EW24", "EW23", 3240.0, 128.0),
            MrtEdge("EWL", "mainline", "forward", "EW23", "EW24", 3240.0, 308.0)
        )
        val memberships = listOf(
            MrtMembership("EW23", "EWL", "EW23", 23, "mainline"),
            MrtMembership("EW24", "EWL", "EW24", 24, "mainline")
        )
        return MrtNetworkGraph(mapOf("EWL" to ewl), mapOf("EW24" to ew24, "EW23" to ew23), edges, memberships)
    }

    @Test
    fun detectsAboveGroundArrivalPassageAndDeparture() {
        val detector = GpsStationPassageDetector(sampleNetwork(), "EWL", initialDirection = "reverse")
        val events = mutableListOf<DetectedStationEvent>()
        var tNs = 1_000_000_000L
        var utc = 1_764_720_000_000L
        // Dwell 10s at EW24
        repeat(10) {
            events += detector.processSample(
                LocationSample(0L, utc, tNs, tNs, 0.1, 1.33315, 103.74229, 12.0, 8.0, 5.0, 0.0, 0.2, 128.0, 5.0, "gps", true, true)
            )
            tNs += 1_000_000_000L
            utc += 1000L
        }
        // Depart toward EW23 (~15-48 m per step, exiting 145 m zone cleanly)
        repeat(8) { i ->
            val f = (i + 1) * 0.015
            events += detector.processSample(
                LocationSample(
                    0L, utc, tNs, tNs, 0.1,
                    1.33315 + f * (1.31512 - 1.33315),
                    103.74229 + f * (103.76524 - 103.74229),
                    12.0, 8.0, 5.0, 15.0, 0.5, 128.0, 5.0, "gps", true, true
                )
            )
            tNs += 1_000_000_000L
            utc += 1000L
        }
        events += detector.flush()
        assertTrue(events.any { it.stationId == "EW24" && it.eventType == "station_arrival" })
        assertTrue(events.any { it.stationId == "EW24" && it.eventType == "coordinate_passage" })
        assertTrue(events.any { it.stationId == "EW24" && it.eventType == "station_departure" })
    }

    @Test
    fun rejectsRestampedCachedFixAndBlocksFalseZeroSpeedDepartureAfterGap() {
        val ewl = MrtLine("EWL", "East West Line", "SMRT Trains", false, true, "operational")
        val ew23 = MrtStation("EW23", "Clementi", "EW23", 1.31512, 103.76524, "above_ground", "operational", false)
        val ew24 = MrtStation("EW24", "Jurong East", "EW24/NS1", 1.33315, 103.74229, "above_ground", "operational", true)
        val ew25 = MrtStation("EW25", "Chinese Garden", "EW25", 1.34235, 103.73260, "above_ground", "operational", false)
        val ew26 = MrtStation("EW26", "Lakeside", "EW26", 1.34426, 103.72095, "above_ground", "operational", false)
        val edges = listOf(
            MrtEdge("EWL", "mainline", "forward", "EW23", "EW24", 3240.0, 308.0),
            MrtEdge("EWL", "mainline", "forward", "EW24", "EW25", 1500.0, 315.0),
            MrtEdge("EWL", "mainline", "forward", "EW25", "EW26", 1300.0, 280.0)
        )
        val memberships = listOf(
            MrtMembership("EW23", "EWL", "EW23", 23, "mainline"),
            MrtMembership("EW24", "EWL", "EW24", 24, "mainline"),
            MrtMembership("EW25", "EWL", "EW25", 25, "mainline"),
            MrtMembership("EW26", "EWL", "EW26", 26, "mainline")
        )
        val net = MrtNetworkGraph(
            mapOf("EWL" to ewl),
            mapOf("EW23" to ew23, "EW24" to ew24, "EW25" to ew25, "EW26" to ew26),
            edges,
            memberships
        )
        val detector = GpsStationPassageDetector(net, "EWL", initialDirection = "forward")
        val events = mutableListOf<DetectedStationEvent>()
        var tNs = 1_000_000_000L
        var utc = 1_796_308_480_000L

        // Dwell 10s at EW23 Clementi
        repeat(10) {
            events += detector.processSample(
                LocationSample(0L, utc, tNs, tNs, 0.1, 1.31512, 103.76524, 20.0, 2.5, 5.0, 0.0, 0.2, 0.0, 5.0, "gps", true, true)
            )
            tNs += 1_000_000_000L
            utc += 1000L
        }

        // Simulate 122s screen-off GPS blackout, followed by Samsung re-stamped cached fix (same coord, speed=null)
        tNs += 122_000_000_000L
        utc += 122_000L
        events += detector.processSample(
            LocationSample(0L, utc, tNs, tNs, 0.0, 1.31512, 103.76524, 20.0, 2.5, 5.0, null, null, null, null, "gps", true, true)
        )

        // 3s later, fresh fix far past EW23 with speed=0.0 (first re-lock fix)
        tNs += 3_000_000_000L
        utc += 3_000L
        events += detector.processSample(
            LocationSample(0L, utc, tNs, tNs, 0.1, 1.32693, 103.75739, 20.0, 12.0, 5.0, 0.0, 0.5, 308.0, 5.0, "gps", true, true)
        )

        // Later arrive at EW26 Lakeside (skipping EW24 & EW25)
        tNs += 400_000_000_000L
        utc += 400_000L
        repeat(10) {
            events += detector.processSample(
                LocationSample(0L, utc, tNs, tNs, 0.1, 1.34426, 103.72095, 20.0, 2.5, 5.0, 0.0, 0.2, 270.0, 5.0, "gps", true, true)
            )
            tNs += 1_000_000_000L
            utc += 1000L
        }
        events += detector.flush()

        assertTrue(events.any { it.stationId == "EW23" && it.eventType == "station_arrival" })
        // Bogus 0.0 m/s post-gap departure must NOT be emitted
        assertFalse(events.any { it.stationId == "EW23" && it.eventType == "station_departure" })
        // Missing stations EW24 & EW25 must be flagged
        val missing = events.filter { it.eventType == "missing_station" }.map { it.stationId }.toSet()
        assertEquals(setOf("EW24", "EW25"), missing)
    }

    @Test
    fun imuStopDetectorDetectsDwellsAndMergesPhoneHandlingBurst() {
        val imu = ImuStopDetector()
        val events = mutableListOf<DetectedStationEvent>()
        var tNs = 1_000_000_000L
        var utc = 1_796_308_224_000L

        fun feedSeconds(seconds: Int, mag: Float) {
            val batch = mutableListOf<MotionSample>()
            repeat(seconds * 50) {
                batch += MotionSample("linear_acceleration", utc, tNs, mag, 0f, 0f, 3)
                tNs += 20_000_000L
                utc += 20L
            }
            events += imu.processBatch(batch)
        }

        // Moving 60s -> Stop 1 (18s quiet + 10s pocket handling + 16s quiet = 1 merged stop) -> Moving 120s -> Stop 2 (25s quiet) -> Moving 60s
        feedSeconds(60, 0.50f)
        feedSeconds(18, 0.12f)
        feedSeconds(10, 1.40f)
        feedSeconds(16, 0.13f)
        feedSeconds(120, 0.55f)
        feedSeconds(25, 0.14f)
        feedSeconds(60, 0.48f)
        events += imu.flush()

        assertEquals(2, imu.detectedStopCount)
        val arrivals = events.filter { it.eventType == "imu_stop_arrival" }
        val departures = events.filter { it.eventType == "imu_stop_departure" }
        assertEquals(2, arrivals.size)
        assertEquals(2, departures.size)
        // Merged Stop 1 should span ~44s (including the 10s handling burst inside the stop)
        val stop1DurS = (departures[0].eventElapsedNs - arrivals[0].eventElapsedNs) / 1e9
        assertTrue("Expected merged dwell >= 35s, got $stop1DurS", stop1DurS >= 35.0)
        // Stop 2 should be ~25s
        val stop2DurS = (departures[1].eventElapsedNs - arrivals[1].eventElapsedNs) / 1e9
        assertTrue("Expected stop 2 dwell >= 20s, got $stop2DurS", stop2DurS >= 20.0)
    }

    @Test
    fun imuStopDetectorSeparatesSmoothSeatedTrainStopsBelowOldFixedThreshold() {
        val imu = ImuStopDetector()
        val events = mutableListOf<DetectedStationEvent>()
        var tNs = 1_000_000_000L
        var utc = 1_796_483_369_000L

        fun feedSeconds(seconds: Int, mag: Float) {
            val batch = mutableListOf<MotionSample>()
            repeat(seconds * 50) {
                batch += MotionSample("linear_acceleration", utc, tNs, mag, 0f, 0f, 3)
                tNs += 20_000_000L
                utc += 20L
            }
            events += imu.processBatch(batch)
        }

        // Smooth seated ride (like Dec 5 Night EWL): cruising=0.22 m/s^2, stopped=0.08 m/s^2
        // Previously fixed 0.26 m/s^2 exit merged all of these into a single 1300s blob!
        repeat(4) {
            feedSeconds(80, 0.22f)
            feedSeconds(25, 0.08f)
        }
        feedSeconds(60, 0.22f)
        events += imu.flush()

        assertEquals(4, imu.detectedStopCount)
    }

    @Test
    fun autoDetectsLineSwitchesAtInterchangeAndSupportsManualOverride() {
        val ewl = MrtLine("EWL", "East West Line", "SMRT Trains", false, true, "operational")
        val nsl = MrtLine("NSL", "North South Line", "SMRT Trains", false, false, "operational")
        val tel = MrtLine("TEL", "Thomson-East Coast Line", "SMRT Trains", false, false, "operational")
        val ew23 = MrtStation("EW23", "Clementi", "EW23", 1.31512, 103.76524, "above_ground", "operational", false)
        val ew24 = MrtStation("EW24", "Jurong East", "EW24/NS1", 1.33315, 103.74229, "above_ground", "operational", true)
        val ns2 = MrtStation("NS2", "Bukit Batok", "NS2", 1.34903, 103.74957, "above_ground", "operational", false)
        val te5 = MrtStation("TE5", "Lentor", "TE5", 1.38550, 103.83570, "underground", "operational", false)
        val edges = listOf(
            MrtEdge("EWL", "mainline", "forward", "EW23", "EW24", 3240.0, 308.0),
            MrtEdge("NSL", "mainline", "forward", "EW24", "NS2", 1950.0, 25.0)
        )
        val memberships = listOf(
            MrtMembership("EW23", "EWL", "EW23", 23, "mainline"),
            MrtMembership("EW24", "EWL", "EW24", 24, "mainline"),
            MrtMembership("EW24", "NSL", "NS1", 1, "mainline"),
            MrtMembership("NS2", "NSL", "NS2", 2, "mainline"),
            MrtMembership("TE5", "TEL", "TE5", 5, "mainline")
        )
        val net = MrtNetworkGraph(
            mapOf("EWL" to ewl, "NSL" to nsl, "TEL" to tel),
            mapOf("EW23" to ew23, "EW24" to ew24, "NS2" to ns2, "TE5" to te5),
            edges,
            memberships
        )
        val detector = GpsStationPassageDetector(net, initialLineCode = "AUTO")
        val events = mutableListOf<DetectedStationEvent>()
        var tNs = 1_000_000_000L
        var utc = 1_796_500_000_000L

        fun dwellAt(lat: Double, lon: Double) {
            repeat(10) {
                events += detector.processSample(
                    LocationSample(0L, utc, tNs, tNs, 0.1, lat, lon, 15.0, 3.0, 4.0, 0.0, 0.2, 0.0, 5.0, "gps", true, true)
                )
                tNs += 1_000_000_000L
                utc += 1000L
            }
            // Move away > 200m so station finalizes
            tNs += 2_000_000_000L
            utc += 2000L
            events += detector.processSample(
                LocationSample(0L, utc, tNs, tNs, 0.1, lat + 0.004, lon + 0.004, 15.0, 3.0, 4.0, 12.0, 0.3, 45.0, 5.0, "gps", true, true)
            )
            tNs += 2_000_000_000L
            utc += 2000L
        }

        // Start in AUTO -> EW23 locks EWL -> EW24 interchange -> NS2 auto-switches to NSL!
        dwellAt(ew23.latitude, ew23.longitude)
        assertEquals("EWL", detector.activeLineCode)
        dwellAt(ew24.latitude, ew24.longitude)
        assertEquals("EWL", detector.activeLineCode)
        dwellAt(ns2.latitude, ns2.longitude)
        assertEquals("NSL", detector.activeLineCode)
        assertTrue(events.any { it.eventType == "line_switch" && it.supportingEvidenceJson.contains("\"to_line\":\"NSL\"") })

        // Manual override to underground TE5 switches activeLineCode -> TEL immediately
        val overrideEvs = detector.onManualStationOverride("TE5", utc, tNs)
        assertEquals("TEL", detector.activeLineCode)
        assertEquals("Lentor", detector.latestStationName)
        assertTrue(overrideEvs.any { it.eventType == "manual_station_override" && it.stationId == "TE5" })
        assertTrue(overrideEvs.any { it.eventType == "line_switch" && it.supportingEvidenceJson.contains("\"to_line\":\"TEL\"") })
    }

    @Test
    fun liveImuSummaryDetectsWalkingStepsAndMagneticTractionSurge() {
        val imu = ImuStopDetector()
        var tNs = 1_000_000_000L
        var utc = 1_796_500_000_000L
        val batch = mutableListOf<MotionSample>()
        // 3 seconds of smooth train + magnetic traction surge + 3 hardware steps
        repeat(3 * 50) { i ->
            batch += MotionSample("linear_acceleration", utc, tNs, 0.15f, 0.05f, 0.02f, 3)
            val magVal = if (i % 2 == 0) 90f else 130f // high std -> Traction Surge
            batch += MotionSample("magnetometer", utc, tNs, magVal, 0f, 0f, 3)
            if (i == 20 || i == 60 || i == 100) {
                batch += MotionSample("step_detector", utc, tNs, 1f, 0f, 0f, 3)
            }
            tNs += 20_000_000L
            utc += 20L
        }
        imu.processBatch(batch)
        val summary = imu.liveSummary
        assertEquals("WALKING / TRANSFER", summary.motionState)
        assertEquals(3L, summary.stepCount)
        assertEquals("Traction Surge", summary.magTractionLabel)
    }
}
