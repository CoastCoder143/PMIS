package org.pmis.modules.mrt

import org.pmis.core.*
import java.util.ArrayDeque
import kotlin.math.abs

class MrtNetworkGraph(
    val lines: Map<String, MrtLine>,
    val stations: Map<String, MrtStation>,
    val edges: List<MrtEdge>,
    val memberships: List<MrtMembership>
) {
    private val adj: Map<Pair<String, String>, List<MrtEdge>> =
        edges.groupBy { it.lineCode to it.fromStationId }

    private val lineStations: Map<String, List<MrtStation>> = buildMap {
        val grouped = memberships
            .filter { it.branchName != "non_operational" }
            .groupBy { it.lineCode }
        for ((lcode, list) in grouped) {
            val seen = HashSet<String>()
            val out = mutableListOf<MrtStation>()
            for (m in list) {
                val stn = stations[m.stationId]
                if (stn != null && stn.operationalStatus == "operational" && seen.add(m.stationId)) {
                    out.add(stn)
                }
            }
            put(lcode, out)
        }
    }

    fun operationalStationsOnLine(lineCode: String): List<MrtStation> =
        lineStations[lineCode].orEmpty()

    fun outgoingEdges(lineCode: String, stationId: String, direction: String? = null): List<MrtEdge> {
        val list = adj[lineCode to stationId].orEmpty()
        return if (direction == null) list else list.filter { it.direction == direction }
    }

    fun getEdge(lineCode: String, fromId: String, toId: String): MrtEdge? =
        adj[lineCode to fromId]?.firstOrNull { it.toStationId == toId }

    fun nearestStation(lat: Double, lon: Double, lineCode: String): Pair<MrtStation, Double>? {
        return operationalStationsOnLine(lineCode)
            .map { it to GeoMath.haversineMeters(lat, lon, it.latitude, it.longitude) }
            .minByOrNull { it.second }
    }

    fun shortestLinePath(lineCode: String, startId: String, endId: String, direction: String? = null): List<String>? {
        if (startId == endId) return listOf(startId)
        val queue = ArrayDeque<List<String>>()
        val visited = HashSet<String>()
        queue.add(listOf(startId))
        visited.add(startId)
        while (queue.isNotEmpty()) {
            val path = queue.removeFirst()
            val curr = path.last()
            for (edge in outgoingEdges(lineCode, curr, direction)) {
                val nxt = edge.toStationId
                if (nxt == endId) return path + nxt
                if (visited.add(nxt)) {
                    queue.add(path + nxt)
                }
            }
        }
        return null
    }
}

data class GpsDetectorConfig(
    val proximityRadiusM: Double = 100.0,
    val exitHysteresisRadiusM: Double = 145.0,
    val maxAccuracyM: Double = 35.0,
    val maxLocationAgeS: Double = 5.0,
    val maxFixGapS: Double = 5.0,
    val duplicateCoordEpsilonM: Double = 1.0,
    val stationarySpeedMps: Double = 1.1,
    val departureSpeedMps: Double = 1.6,
    val minStationaryDurationS: Double = 8.0,
    val unexpectedStopMinDurationS: Double = 12.0
)

/**
 * Pure-Kotlin GPS station passage, arrival, departure, and unexpected-stop detector.
 * Algorithm ID: gps_passage_v1.1.0 (mirrors python/pmis/algorithms/gps_station_detector.py).
 */
class GpsStationPassageDetector(
    private val network: MrtNetworkGraph,
    private val lineCode: String,
    initialDirection: String? = null,
    initialBoardingStationId: String? = null,
    private val config: GpsDetectorConfig = GpsDetectorConfig()
) {
    companion object {
        const val ALGORITHM_VERSION = "gps_passage_v1.1.0"
    }

    var inferredDirection: String? = initialDirection
        private set
    var lastStationId: String? = initialBoardingStationId
        private set

    private var activeStation: MrtStation? = null
    private var entryFix: LocationSample? = null
    private var bestDistM: Double = Double.POSITIVE_INFINITY
    private var bestCpaUtcMs: Long? = null
    private var bestCpaNs: Long? = null
    private var bestCpaUncertaintyS: Double? = null
    private var bestCpaAccM: Double? = null
    private var stationaryStartFix: LocationSample? = null
    private var arrivalEmitted: Boolean = false
    private var departureFix: LocationSample? = null
    private var outStopStartFix: LocationSample? = null
    private var prevValidFix: LocationSample? = null

    val latestStationName: String?
        get() = (activeStation ?: lastStationId?.let { network.stations[it] })?.stationName

    fun nextExpectedStationName(): String? {
        val refId = activeStation?.stationId ?: lastStationId ?: return null
        val edges = network.outgoingEdges(lineCode, refId, inferredDirection)
        val targetId = edges.firstOrNull()?.toStationId ?: return null
        return network.stations[targetId]?.stationName
    }

    fun processSample(fix: LocationSample): List<DetectedStationEvent> {
        if (!fix.isGnssAvailable || !fix.isFresh) return emptyList()
        if (fix.fixAgeS > config.maxLocationAgeS) return emptyList()
        val accM = fix.accuracyM
        if (accM != null && accM > config.maxAccuracyM) return emptyList()

        // Guard against re-stamped cached GPS fixes emitted after a >maxFixGapS screen-off gap
        val prev = prevValidFix
        val dtFromPrevS = if (prev != null) {
            (fix.elapsedRealtimeNs - prev.elapsedRealtimeNs) / 1e9
        } else {
            0.0
        }
        val isPostGap = prev != null && dtFromPrevS > config.maxFixGapS
        if (isPostGap && prev != null) {
            val movedM = GeoMath.haversineMeters(prev.latitude, prev.longitude, fix.latitude, fix.longitude)
            if (movedM < config.duplicateCoordEpsilonM) return emptyList()
            if (fix.provider == "gps" && fix.speedMps == null) return emptyList()
        }

        val emitted = mutableListOf<DetectedStationEvent>()
        val stn = activeStation

        if (stn != null) {
            val dist = GeoMath.haversineMeters(fix.latitude, fix.longitude, stn.latitude, stn.longitude)
            if (dist <= config.exitHysteresisRadiusM) {
                val p = prevValidFix
                if (p != null && !isPostGap) {
                    val (frac, cpaDist) = GeoMath.cpaPassageFraction(
                        p.latitude, p.longitude, fix.latitude, fix.longitude, stn.latitude, stn.longitude
                    )
                    if (cpaDist < bestDistM) {
                        bestDistM = cpaDist
                        bestCpaNs = (p.elapsedRealtimeNs + frac * (fix.elapsedRealtimeNs - p.elapsedRealtimeNs)).toLong()
                        bestCpaUtcMs = (p.utcEpochMs + frac * (fix.utcEpochMs - p.utcEpochMs)).toLong()
                        val dtS = abs(fix.elapsedRealtimeNs - p.elapsedRealtimeNs) / 1e9
                        val spdEst = maxOf(fix.speedMps ?: 5.0, 2.0)
                        val accVal = fix.accuracyM ?: 15.0
                        bestCpaUncertaintyS = maxOf(0.5 * dtS, accVal / spdEst * 0.5)
                        bestCpaAccM = fix.accuracyM
                    }
                }
                if (dist < bestDistM) {
                    bestDistM = dist
                    bestCpaNs = fix.elapsedRealtimeNs
                    bestCpaUtcMs = fix.utcEpochMs
                    bestCpaAccM = fix.accuracyM
                }
                val spd = fix.speedMps
                if (spd != null && spd <= config.stationarySpeedMps) {
                    if (stationaryStartFix == null) stationaryStartFix = fix
                    val dwellS = (fix.elapsedRealtimeNs - stationaryStartFix!!.elapsedRealtimeNs) / 1e9
                    if (!arrivalEmitted && dwellS >= config.minStationaryDurationS) {
                        arrivalEmitted = true
                        val (conf, score) = scoreConfidence(bestCpaAccM, bestDistM, true)
                        emitted.add(
                            DetectedStationEvent(
                                stationId = stn.stationId,
                                eventType = "station_arrival",
                                eventUtcMs = stationaryStartFix!!.utcEpochMs,
                                eventElapsedNs = stationaryStartFix!!.elapsedRealtimeNs,
                                timestampUncertaintyS = 1.0,
                                detectionMethod = "gps_speed_dwell",
                                supportingEvidenceJson = """{"distance_m":${"%.2f".format(dist)}}""",
                                confidenceLevel = conf,
                                confidenceScore = score,
                                gpsAvailable = true,
                                algorithmVersion = ALGORITHM_VERSION
                            )
                        )
                    }
                } else if (!isPostGap && arrivalEmitted && departureFix == null && spd != null && spd >= config.departureSpeedMps) {
                    departureFix = fix
                }
                prevValidFix = fix
                return emitted
            } else {
                // Only synthesize exit departure when continuous (not after a GPS blackout) and moving
                val exitSpd = fix.speedMps
                if (arrivalEmitted && departureFix == null && !isPostGap && (exitSpd == null || exitSpd >= config.departureSpeedMps)) {
                    departureFix = fix
                }
                emitted.addAll(finalizeActiveStation())
            }
        }

        // Outside station zone: evaluate candidates
        val cands = if (lastStationId == null) {
            network.operationalStationsOnLine(lineCode)
        } else {
            val edges = network.outgoingEdges(lineCode, lastStationId!!, inferredDirection)
            listOfNotNull(network.stations[lastStationId!!]) +
                edges.mapNotNull { network.stations[it.toStationId] }
        }
        var bestCand = cands
            .map { it to GeoMath.haversineMeters(fix.latitude, fix.longitude, it.latitude, it.longitude) }
            .minByOrNull { it.second }
        if (bestCand == null || bestCand.second > config.proximityRadiusM) {
            val fallback = network.nearestStation(fix.latitude, fix.longitude, lineCode)
            if (fallback != null && fallback.second <= config.proximityRadiusM) {
                bestCand = fallback
            }
        }

        if (bestCand != null && bestCand.second <= config.proximityRadiusM && bestCand.first.stationId != lastStationId) {
            val stopEvent = closeUnexpectedStopIfNeeded(fix)
            if (stopEvent != null) emitted.add(stopEvent)

            activeStation = bestCand.first
            entryFix = fix
            bestDistM = bestCand.second
            bestCpaUtcMs = fix.utcEpochMs
            bestCpaNs = fix.elapsedRealtimeNs
            bestCpaAccM = fix.accuracyM
            bestCpaUncertaintyS = 1.0
            val fixSpd = fix.speedMps
            if (fixSpd != null && fixSpd <= config.stationarySpeedMps) {
                stationaryStartFix = fix
            }
            emitted.add(
                DetectedStationEvent(
                    stationId = bestCand.first.stationId,
                    eventType = "proximity_entry",
                    eventUtcMs = fix.utcEpochMs,
                    eventElapsedNs = fix.elapsedRealtimeNs,
                    timestampUncertaintyS = 1.0,
                    detectionMethod = "gps_proximity_entry",
                    supportingEvidenceJson = """{"radius_m":${config.proximityRadiusM}}""",
                    confidenceLevel = DetectionConfidence.PROBABLE,
                    confidenceScore = 0.75,
                    gpsAvailable = true,
                    algorithmVersion = ALGORITHM_VERSION
                )
            )
        } else {
            val lineMinDist = network.nearestStation(fix.latitude, fix.longitude, lineCode)?.second ?: Double.POSITIVE_INFINITY
            val fixSpdOut = fix.speedMps
            if (lineMinDist > config.exitHysteresisRadiusM && fixSpdOut != null && fixSpdOut <= config.stationarySpeedMps) {
                if (outStopStartFix == null) outStopStartFix = fix
            } else {
                val stopEvent = closeUnexpectedStopIfNeeded(fix)
                if (stopEvent != null) emitted.add(stopEvent)
            }
        }

        prevValidFix = fix
        return emitted
    }

    fun flush(): List<DetectedStationEvent> = finalizeActiveStation()

    private fun closeUnexpectedStopIfNeeded(currFix: LocationSample): DetectedStationEvent? {
        val start = outStopStartFix ?: return null
        outStopStartFix = null
        val durS = (currFix.elapsedRealtimeNs - start.elapsedRealtimeNs) / 1e9
        if (durS < config.unexpectedStopMinDurationS) return null
        return DetectedStationEvent(
            stationId = null,
            eventType = "unexpected_stop",
            eventUtcMs = start.utcEpochMs,
            eventElapsedNs = start.elapsedRealtimeNs,
            timestampUncertaintyS = 1.5,
            detectionMethod = "gps_midsegment_stationary",
            supportingEvidenceJson = """{"duration_s":${"%.2f".format(durS)}}""",
            confidenceLevel = DetectionConfidence.HIGH,
            confidenceScore = 0.9,
            gpsAvailable = true,
            algorithmVersion = ALGORITHM_VERSION
        )
    }

    private fun finalizeActiveStation(): List<DetectedStationEvent> {
        val stn = activeStation ?: return emptyList()
        val entry = entryFix ?: return emptyList()
        val out = mutableListOf<DetectedStationEvent>()

        if (lastStationId != null && lastStationId != stn.stationId) {
            val prevStnId = lastStationId!!
            val edge = network.getEdge(lineCode, prevStnId, stn.stationId)
            if (edge != null) {
                inferredDirection = edge.direction
            } else {
                val path = network.shortestLinePath(lineCode, prevStnId, stn.stationId, inferredDirection)
                    ?: network.shortestLinePath(lineCode, prevStnId, stn.stationId, null)
                if (path != null && path.size > 2) {
                    val firstEdge = network.getEdge(lineCode, path[0], path[1])
                    if (firstEdge != null && inferredDirection == null) {
                        inferredDirection = firstEdge.direction
                    }
                    for (skippedId in path.subList(1, path.size - 1)) {
                        out.add(
                            DetectedStationEvent(
                                stationId = skippedId,
                                eventType = "missing_station",
                                eventUtcMs = entry.utcEpochMs,
                                eventElapsedNs = entry.elapsedRealtimeNs,
                                timestampUncertaintyS = null,
                                detectionMethod = "topology_gap_inference",
                                supportingEvidenceJson = """{"from_station":"$prevStnId","to_station":"${stn.stationId}"}""",
                                confidenceLevel = DetectionConfidence.MISSING,
                                confidenceScore = 0.0,
                                gpsAvailable = false,
                                algorithmVersion = ALGORITHM_VERSION,
                                detectionStatus = "missing"
                            )
                        )
                    }
                }
            }
        }

        val (conf, score) = scoreConfidence(bestCpaAccM, bestDistM, arrivalEmitted)
        val cpaNs = bestCpaNs
        val cpaUtc = bestCpaUtcMs
        if (cpaNs != null && cpaUtc != null) {
            out.add(
                DetectedStationEvent(
                    stationId = stn.stationId,
                    eventType = "coordinate_passage",
                    eventUtcMs = cpaUtc,
                    eventElapsedNs = cpaNs,
                    timestampUncertaintyS = bestCpaUncertaintyS,
                    detectionMethod = "gps_cpa_interpolation",
                    supportingEvidenceJson = """{"closest_distance_m":${"%.2f".format(bestDistM)}}""",
                    confidenceLevel = conf,
                    confidenceScore = score,
                    gpsAvailable = true,
                    algorithmVersion = ALGORITHM_VERSION
                )
            )
        }

        if (!arrivalEmitted) {
            out.add(
                DetectedStationEvent(
                    stationId = stn.stationId,
                    eventType = "station_pass_through",
                    eventUtcMs = cpaUtc ?: entry.utcEpochMs,
                    eventElapsedNs = cpaNs ?: entry.elapsedRealtimeNs,
                    timestampUncertaintyS = bestCpaUncertaintyS ?: 1.5,
                    detectionMethod = "gps_speed_no_dwell",
                    supportingEvidenceJson = """{"closest_distance_m":${"%.2f".format(bestDistM)}}""",
                    confidenceLevel = conf,
                    confidenceScore = score,
                    gpsAvailable = true,
                    algorithmVersion = ALGORITHM_VERSION
                )
            )
        } else if (departureFix != null) {
            val dep = departureFix!!
            out.add(
                DetectedStationEvent(
                    stationId = stn.stationId,
                    eventType = "station_departure",
                    eventUtcMs = dep.utcEpochMs,
                    eventElapsedNs = dep.elapsedRealtimeNs,
                    timestampUncertaintyS = 1.0,
                    detectionMethod = "gps_speed_departure",
                    supportingEvidenceJson = """{"speed_mps":${dep.speedMps ?: 0.0}}""",
                    confidenceLevel = conf,
                    confidenceScore = score,
                    gpsAvailable = true,
                    algorithmVersion = ALGORITHM_VERSION
                )
            )
        }

        lastStationId = stn.stationId
        activeStation = null
        entryFix = null
        bestDistM = Double.POSITIVE_INFINITY
        bestCpaUtcMs = null
        bestCpaNs = null
        bestCpaUncertaintyS = null
        bestCpaAccM = null
        stationaryStartFix = null
        arrivalEmitted = false
        departureFix = null
        return out
    }

    private fun scoreConfidence(accM: Double?, minDistM: Double, hasStop: Boolean): Pair<DetectionConfidence, Double> {
        val acc = accM ?: 25.0
        var score = 1.0 - minOf(0.45, acc / 80.0) - minOf(0.35, minDistM / 250.0)
        if (hasStop) score = minOf(0.99, score + 0.08)
        score = score.coerceIn(0.10, 0.99)
        val level = when {
            acc <= 25.0 && minDistM <= 65.0 -> DetectionConfidence.HIGH
            minDistM <= 110.0 -> DetectionConfidence.PROBABLE
            else -> DetectionConfidence.AMBIGUOUS
        }
        return level to score
    }
}
