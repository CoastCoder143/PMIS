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
}
