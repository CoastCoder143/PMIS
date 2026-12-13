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

    private val edgesByFrom: Map<String, List<MrtEdge>> =
        edges.groupBy { it.fromStationId }

    private val stationLines: Map<String, List<String>> = buildMap {
        val grouped = memberships
            .filter { it.branchName != "non_operational" }
            .groupBy { it.stationId }
        for ((sid, list) in grouped) {
            put(sid, list.map { it.lineCode }.distinct())
        }
    }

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

    private val allOperational: List<MrtStation> =
        stations.values.filter { it.operationalStatus == "operational" }

    fun operationalStationsOnLine(lineCode: String): List<MrtStation> =
        lineStations[lineCode].orEmpty()

    fun allOperationalStations(): List<MrtStation> = allOperational

    fun linesForStation(stationId: String): List<String> =
        stationLines[stationId].orEmpty()

    fun outgoingEdges(lineCode: String, stationId: String, direction: String? = null): List<MrtEdge> {
        val list = adj[lineCode to stationId].orEmpty()
        return if (direction == null) list else list.filter { it.direction == direction }
    }

    fun getEdge(lineCode: String, fromId: String, toId: String): MrtEdge? =
        adj[lineCode to fromId]?.firstOrNull { it.toStationId == toId }

    fun findConnectingEdgeAnyLine(fromId: String, toId: String): MrtEdge? =
        edgesByFrom[fromId]?.firstOrNull { it.toStationId == toId }

    fun nearestStation(lat: Double, lon: Double, lineCode: String): Pair<MrtStation, Double>? {
        return operationalStationsOnLine(lineCode)
            .map { it to GeoMath.haversineMeters(lat, lon, it.latitude, it.longitude) }
            .minByOrNull { it.second }
    }

    fun nearestStationAnyLine(lat: Double, lon: Double): Pair<MrtStation, Double>? {
        return allOperational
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

    fun findShortestPathAnyLine(startId: String, endId: String): Pair<String, List<String>>? {
        val commonLines = linesForStation(startId).intersect(linesForStation(endId).toSet())
        for (lcode in commonLines) {
            val p = shortestLinePath(lcode, startId, endId, null)
            if (p != null) return lcode to p
        }
        return null
    }
}

data class GpsDetectorConfig(
    val proximityRadiusM: Double = 125.0,
    val exitHysteresisRadiusM: Double = 175.0,
    val maxAccuracyM: Double = 35.0,
    val maxNetworkAccuracyM: Double = 85.0,
    val networkFallbackAfterGpsGapS: Double = 6.0,
    val maxLocationAgeS: Double = 5.0,
    val maxFixGapS: Double = 5.0,
    val duplicateCoordEpsilonM: Double = 1.0,
    val stationarySpeedMps: Double = 1.1,
    val departureSpeedMps: Double = 1.6,
    val minStationaryDurationS: Double = 8.0,
    val unexpectedStopMinDurationS: Double = 12.0,
    val departureConfirmFixes: Int = 3,
    val maxDepartureAccuracyM: Double = 25.0,
    val interchangeAutoSwitchMinSteps: Int = 60,
    val interchangeAutoSwitchCooldownS: Double = 240.0
)

/**
 * Pure-Kotlin GPS (+ optional AOSP NETWORK_PROVIDER fallback when GPS is blocked) station passage,
 * arrival, departure, multi-line auto-detect & interchange switcher.
 * Algorithm ID: gps_passage_v1.5.0 (mirrors python/pmis/algorithms/gps_station_detector.py).
 */
class GpsStationPassageDetector(
    private val network: MrtNetworkGraph,
    initialLineCode: String = "AUTO",
    initialDirection: String? = null,
    initialBoardingStationId: String? = null,
    private val config: GpsDetectorConfig = GpsDetectorConfig()
) {
    companion object {
        const val ALGORITHM_VERSION = "gps_passage_v1.5.0"
        const val AUTO_LINE = "AUTO"
    }

    var activeLineCode: String? = if (initialLineCode.equals(AUTO_LINE, ignoreCase = true) || initialLineCode.isBlank()) {
        initialBoardingStationId?.let { sid ->
            val lines = network.linesForStation(sid)
            if (lines.size == 1) lines.first() else null
        }
    } else {
        initialLineCode
    }
        private set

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
    private var pendingDepartureFix: LocationSample? = null
    private var consecutiveDepartureFixes: Int = 0
    private var departureFix: LocationSample? = null
    private var outStopStartFix: LocationSample? = null
    private var prevValidFix: LocationSample? = null
    private var lastValidGpsNs: Long? = null
    private var activeUsedGnss: Boolean = true
    private var lastStepSwitchStationId: String? = null
    private var lastStepSwitchElapsedNs: Long = 0L

    val latestStationName: String?
        get() = (activeStation ?: lastStationId?.let { network.stations[it] })?.stationName

    fun nextExpectedStationId(): String? {
        val refId = activeStation?.stationId ?: lastStationId ?: return null
        val lcode = activeLineCode ?: return null
        val edges = network.outgoingEdges(lcode, refId, inferredDirection)
        return edges.firstOrNull()?.toStationId
    }

    fun nextExpectedStationName(): String? {
        val targetId = nextExpectedStationId() ?: return null
        return network.stations[targetId]?.stationName
    }

    fun onInterchangeWalkSteps(
        stepsSinceArrival: Int,
        utcMs: Long,
        elapsedNs: Long
    ): List<DetectedStationEvent> {
        if (stepsSinceArrival < config.interchangeAutoSwitchMinSteps) return emptyList()
        val refId = activeStation?.stationId ?: lastStationId ?: return emptyList()
        val prevLine = activeLineCode ?: return emptyList()
        val lines = network.linesForStation(refId)
        if (lines.size != 2 || prevLine !in lines) return emptyList()
        val cooldownNs = (config.interchangeAutoSwitchCooldownS * 1_000_000_000.0).toLong()
        if (lastStepSwitchStationId == refId && (elapsedNs - lastStepSwitchElapsedNs) < cooldownNs) {
            return emptyList()
        }
        val newLine = lines.firstOrNull { it != prevLine } ?: return emptyList()
        activeLineCode = newLine
        inferredDirection = null
        lastStepSwitchStationId = refId
        lastStepSwitchElapsedNs = elapsedNs
        return listOf(
            buildLineSwitchEvent(
                fromLine = prevLine,
                toLine = newLine,
                viaStationId = refId,
                utcMs = utcMs,
                elapsedNs = elapsedNs,
                method = "pedometer_2line_interchange_switch"
            )
        )
    }

    /**
     * Allows the user to manually tell PMIS which station they are currently at (even underground
     * or when switching lines at an interchange). Updates activeLineCode & lastStationId immediately.
     */
    fun onManualStationOverride(stationId: String, utcMs: Long, elapsedNs: Long): List<DetectedStationEvent> {
        val stn = network.stations[stationId] ?: return emptyList()
        val out = mutableListOf<DetectedStationEvent>()

        if (activeStation != null && activeStation!!.stationId != stationId) {
            out.addAll(finalizeActiveStation())
        }

        val prevId = lastStationId
        val prevLine = activeLineCode
        val stnLines = network.linesForStation(stationId)

        if (prevId != null && prevId != stationId) {
            val directOnCur = prevLine?.let { network.getEdge(it, prevId, stationId) }
            if (directOnCur != null) {
                inferredDirection = directOnCur.direction
            } else {
                val anyEdge = network.findConnectingEdgeAnyLine(prevId, stationId)
                if (anyEdge != null) {
                    if (prevLine != null && prevLine != anyEdge.lineCode) {
                        out.add(buildLineSwitchEvent(prevLine, anyEdge.lineCode, prevId, utcMs, elapsedNs, "manual_station_override"))
                    }
                    activeLineCode = anyEdge.lineCode
                    inferredDirection = anyEdge.direction
                } else if (stnLines.size == 1 && stnLines.first() != prevLine) {
                    val newLine = stnLines.first()
                    if (prevLine != null) {
                        out.add(buildLineSwitchEvent(prevLine, newLine, stationId, utcMs, elapsedNs, "manual_station_override"))
                    }
                    activeLineCode = newLine
                    inferredDirection = null
                }
            }
        } else if (activeLineCode == null && stnLines.size == 1) {
            activeLineCode = stnLines.first()
        } else if (prevLine != null && stnLines.isNotEmpty() && prevLine !in stnLines) {
            val newLine = stnLines.first()
            out.add(buildLineSwitchEvent(prevLine, newLine, stationId, utcMs, elapsedNs, "manual_station_override"))
            activeLineCode = newLine
            inferredDirection = null
        }

        lastStationId = stationId
        out.add(
            DetectedStationEvent(
                stationId = stationId,
                eventType = "manual_station_override",
                eventUtcMs = utcMs,
                eventElapsedNs = elapsedNs,
                timestampUncertaintyS = 0.5,
                detectionMethod = "user_manual_station_confirm",
                supportingEvidenceJson = """{"active_line":"${activeLineCode ?: "AUTO"}","station_name":"${stn.stationName}"}""",
                confidenceLevel = DetectionConfidence.CONFIRMED,
                confidenceScore = 1.0,
                gpsAvailable = prevValidFix != null,
                isManuallyConfirmed = true,
                algorithmVersion = ALGORITHM_VERSION
            )
        )
        return out
    }

    /**
     * Integrates a GPS-free Wi-Fi/Cellular radio fingerprint station match into the active
     * line/direction topology tracker (so underground rides & interchange switches stay tracked
     * even with 0 locked satellites).
     */
    fun onRadioStationMatch(
        stationId: String,
        utcMs: Long,
        elapsedNs: Long
    ): List<DetectedStationEvent> {
        if (network.stations[stationId] == null) return emptyList()
        val out = mutableListOf<DetectedStationEvent>()
        val prevId = lastStationId
        val prevLine = activeLineCode
        val stnLines = network.linesForStation(stationId)

        if (prevId != null && prevId != stationId) {
            val directOnCur = prevLine?.let { network.getEdge(it, prevId, stationId) }
            if (directOnCur != null) {
                inferredDirection = directOnCur.direction
            } else {
                val anyEdge = network.findConnectingEdgeAnyLine(prevId, stationId)
                if (anyEdge != null) {
                    if (prevLine != null && prevLine != anyEdge.lineCode) {
                        out.add(buildLineSwitchEvent(prevLine, anyEdge.lineCode, prevId, utcMs, elapsedNs, "radio_interchange_line_switch"))
                    }
                    activeLineCode = anyEdge.lineCode
                    inferredDirection = anyEdge.direction
                } else {
                    val anyPath = network.findShortestPathAnyLine(prevId, stationId)
                    if (anyPath != null) {
                        val (newLine, path) = anyPath
                        if (prevLine != null && prevLine != newLine) {
                            out.add(buildLineSwitchEvent(prevLine, newLine, prevId, utcMs, elapsedNs, "radio_interchange_line_switch"))
                        }
                        activeLineCode = newLine
                        inferredDirection = network.getEdge(newLine, path[0], path[1])?.direction
                    } else if (stnLines.size == 1 && stnLines.first() != prevLine) {
                        val newLine = stnLines.first()
                        if (prevLine != null) {
                            out.add(buildLineSwitchEvent(prevLine, newLine, stationId, utcMs, elapsedNs, "radio_disjoint_line_switch"))
                        }
                        activeLineCode = newLine
                        inferredDirection = null
                    }
                }
            }
        } else if (activeLineCode == null && stnLines.size == 1) {
            activeLineCode = stnLines.first()
        }

        lastStationId = stationId
        return out
    }

    fun processSample(fix: LocationSample): List<DetectedStationEvent> {
        if (!fix.isFresh) return emptyList()
        if (fix.fixAgeS > config.maxLocationAgeS) return emptyList()

        val isNetworkFallback = !fix.isGnssAvailable && fix.provider == "network"
        if (!fix.isGnssAvailable && !isNetworkFallback) return emptyList()

        val accM = fix.accuracyM
        if (isNetworkFallback) {
            // Only accept AOSP NETWORK_PROVIDER when GPS has been absent for >= networkFallbackAfterGpsGapS
            val lastGps = lastValidGpsNs
            if (lastGps != null && (fix.elapsedRealtimeNs - lastGps) / 1e9 < config.networkFallbackAfterGpsGapS) {
                return emptyList()
            }
            if (accM == null || accM > config.maxNetworkAccuracyM) return emptyList()
        } else {
            if (accM != null && accM > config.maxAccuracyM) return emptyList()
            lastValidGpsNs = fix.elapsedRealtimeNs
        }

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

        val effSpd = effectiveSpeedMps(fix, prev, isPostGap)
        val emitted = mutableListOf<DetectedStationEvent>()
        val stn = activeStation

        if (stn != null) {
            val dist = GeoMath.haversineMeters(fix.latitude, fix.longitude, stn.latitude, stn.longitude)
            if (dist <= config.exitHysteresisRadiusM) {
                if (fix.isGnssAvailable) activeUsedGnss = true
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
                        val spdEst = maxOf(effSpd ?: 5.0, 2.0)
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
                val spd = effSpd
                if (spd != null && spd <= config.stationarySpeedMps) {
                    if (stationaryStartFix == null) stationaryStartFix = fix
                    // Guard against canopy multipath departure spikes: reset pending departure if train is stationary again
                    pendingDepartureFix = null
                    consecutiveDepartureFixes = 0
                    departureFix = null
                    val dwellS = (fix.elapsedRealtimeNs - stationaryStartFix!!.elapsedRealtimeNs) / 1e9
                    if (!arrivalEmitted && dwellS >= config.minStationaryDurationS) {
                        arrivalEmitted = true
                        val (conf, score) = scoreConfidence(bestCpaAccM, bestDistM, true, activeUsedGnss)
                        emitted.add(
                            DetectedStationEvent(
                                stationId = stn.stationId,
                                eventType = "station_arrival",
                                eventUtcMs = stationaryStartFix!!.utcEpochMs,
                                eventElapsedNs = stationaryStartFix!!.elapsedRealtimeNs,
                                timestampUncertaintyS = if (activeUsedGnss) 1.0 else 3.0,
                                detectionMethod = if (activeUsedGnss) "gps_speed_dwell" else "network_provider_dwell",
                                supportingEvidenceJson = """{"distance_m":${"%.2f".format(dist)},"provider":"${fix.provider}"}""",
                                confidenceLevel = conf,
                                confidenceScore = score,
                                gpsAvailable = activeUsedGnss,
                                algorithmVersion = ALGORITHM_VERSION
                            )
                        )
                    }
                } else if (
                    !isPostGap &&
                    arrivalEmitted &&
                    departureFix == null &&
                    spd != null &&
                    spd >= config.departureSpeedMps &&
                    (!fix.isGnssAvailable || (fix.accuracyM ?: 0.0) <= config.maxDepartureAccuracyM)
                ) {
                    if (pendingDepartureFix == null) pendingDepartureFix = fix
                    consecutiveDepartureFixes++
                    if (consecutiveDepartureFixes >= config.departureConfirmFixes) {
                        departureFix = pendingDepartureFix
                    }
                } else if (departureFix == null) {
                    pendingDepartureFix = null
                    consecutiveDepartureFixes = 0
                }
                prevValidFix = fix
                return emitted
            } else {
                val exitSpd = effSpd
                if (arrivalEmitted && departureFix == null && !isPostGap && (exitSpd == null || exitSpd >= config.departureSpeedMps)) {
                    departureFix = pendingDepartureFix ?: fix
                }
                emitted.addAll(finalizeActiveStation())
            }
        }

        // Outside station zone: evaluate active line first, then fall back across ALL MRT lines
        // (supports AUTO line detection and automatic interchange line switching!)
        val curLine = activeLineCode
        var bestCand: Pair<MrtStation, Double>? = null
        if (curLine != null) {
            val cands = if (lastStationId == null) {
                network.operationalStationsOnLine(curLine)
            } else {
                val edges = network.outgoingEdges(curLine, lastStationId!!, inferredDirection)
                listOfNotNull(network.stations[lastStationId!!]) +
                    edges.mapNotNull { network.stations[it.toStationId] }
            }
            bestCand = cands
                .map { it to GeoMath.haversineMeters(fix.latitude, fix.longitude, it.latitude, it.longitude) }
                .minByOrNull { it.second }
            if (bestCand == null || bestCand.second > config.proximityRadiusM) {
                val lineFallback = network.nearestStation(fix.latitude, fix.longitude, curLine)
                if (lineFallback != null && lineFallback.second <= config.proximityRadiusM) {
                    bestCand = lineFallback
                }
            }
        }
        // Multi-line fallback: AUTO mode or switched lines at an interchange
        if (bestCand == null || bestCand.second > config.proximityRadiusM) {
            val anyFallback = network.nearestStationAnyLine(fix.latitude, fix.longitude)
            if (anyFallback != null && anyFallback.second <= config.proximityRadiusM) {
                bestCand = anyFallback
            }
        }

        if (bestCand != null && bestCand.second <= config.proximityRadiusM && bestCand.first.stationId != lastStationId) {
            val stopEvent = closeUnexpectedStopIfNeeded(fix)
            if (stopEvent != null) emitted.add(stopEvent)

            activeStation = bestCand.first
            entryFix = fix
            activeUsedGnss = fix.isGnssAvailable
            bestDistM = bestCand.second
            bestCpaUtcMs = fix.utcEpochMs
            bestCpaNs = fix.elapsedRealtimeNs
            bestCpaAccM = fix.accuracyM
            bestCpaUncertaintyS = if (fix.isGnssAvailable) 1.0 else 3.0
            val fixSpd = effSpd
            if (fixSpd != null && fixSpd <= config.stationarySpeedMps) {
                stationaryStartFix = fix
            }
            emitted.add(
                DetectedStationEvent(
                    stationId = bestCand.first.stationId,
                    eventType = "proximity_entry",
                    eventUtcMs = fix.utcEpochMs,
                    eventElapsedNs = fix.elapsedRealtimeNs,
                    timestampUncertaintyS = if (fix.isGnssAvailable) 1.0 else 3.0,
                    detectionMethod = if (fix.isGnssAvailable) "gps_proximity_entry" else "network_provider_proximity_entry",
                    supportingEvidenceJson = """{"radius_m":${config.proximityRadiusM},"provider":"${fix.provider}"}""",
                    confidenceLevel = DetectionConfidence.PROBABLE,
                    confidenceScore = if (fix.isGnssAvailable) 0.75 else 0.65,
                    gpsAvailable = fix.isGnssAvailable,
                    algorithmVersion = ALGORITHM_VERSION
                )
            )
        } else {
            val minDist = if (curLine != null) {
                network.nearestStation(fix.latitude, fix.longitude, curLine)?.second
            } else {
                network.nearestStationAnyLine(fix.latitude, fix.longitude)?.second
            } ?: Double.POSITIVE_INFINITY
            val fixSpdOut = effSpd
            if (minDist > config.exitHysteresisRadiusM && fixSpdOut != null && fixSpdOut <= config.stationarySpeedMps) {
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

    /**
     * Guards against GNSS chipset cold-start 0.0 m/s reports while position is genuinely advancing
     * at >= 3.0 m/s with tight horizontal accuracy (<= 15 m).
     */
    private fun effectiveSpeedMps(fix: LocationSample, prev: LocationSample?, isPostGap: Boolean): Double? {
        val raw = fix.speedMps
        if (!isPostGap && prev != null && fix.isGnssAvailable && prev.isGnssAvailable) {
            val dtS = (fix.elapsedRealtimeNs - prev.elapsedRealtimeNs) / 1e9
            if (dtS in 0.5..5.0 && (fix.accuracyM ?: 99.0) <= 15.0 && (prev.accuracyM ?: 99.0) <= 15.0) {
                if (raw == null || raw < 0.5) {
                    val derived = GeoMath.haversineMeters(prev.latitude, prev.longitude, fix.latitude, fix.longitude) / dtS
                    if (derived >= 3.0) return derived
                }
            }
        }
        return raw
    }

    private fun buildLineSwitchEvent(
        fromLine: String,
        toLine: String,
        viaStationId: String?,
        utcMs: Long,
        elapsedNs: Long,
        method: String
    ): DetectedStationEvent = DetectedStationEvent(
        stationId = viaStationId,
        eventType = "line_switch",
        eventUtcMs = utcMs,
        eventElapsedNs = elapsedNs,
        timestampUncertaintyS = 1.0,
        detectionMethod = method,
        supportingEvidenceJson = """{"from_line":"$fromLine","to_line":"$toLine","via_station":"${viaStationId ?: ""}"}""",
        confidenceLevel = DetectionConfidence.HIGH,
        confidenceScore = 0.95,
        gpsAvailable = method != "manual_station_override",
        algorithmVersion = ALGORITHM_VERSION
    )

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

        // Resolve active line, direction, automatic interchange switching, and missing stations
        val prevStnId = lastStationId
        val curLine = activeLineCode
        if (prevStnId != null && prevStnId != stn.stationId) {
            val edgeOnCur = curLine?.let { network.getEdge(it, prevStnId, stn.stationId) }
            if (edgeOnCur != null) {
                inferredDirection = edgeOnCur.direction
            } else {
                val pathOnCur = curLine?.let {
                    network.shortestLinePath(it, prevStnId, stn.stationId, inferredDirection)
                        ?: network.shortestLinePath(it, prevStnId, stn.stationId, null)
                }
                if (pathOnCur != null && pathOnCur.size > 2) {
                    val firstEdge = network.getEdge(curLine, pathOnCur[0], pathOnCur[1])
                    if (firstEdge != null && inferredDirection == null) {
                        inferredDirection = firstEdge.direction
                    }
                    for (skippedId in pathOnCur.subList(1, pathOnCur.size - 1)) {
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
                } else {
                    // Check if transition occurred on ANOTHER line (AUTO discovery or interchange line switch!)
                    val anyEdge = network.findConnectingEdgeAnyLine(prevStnId, stn.stationId)
                    val anyPath = if (anyEdge == null) network.findShortestPathAnyLine(prevStnId, stn.stationId) else null
                    if (anyEdge != null) {
                        if (curLine != null && curLine != anyEdge.lineCode) {
                            out.add(buildLineSwitchEvent(curLine, anyEdge.lineCode, prevStnId, entry.utcEpochMs, entry.elapsedRealtimeNs, "gps_interchange_line_switch"))
                        }
                        activeLineCode = anyEdge.lineCode
                        inferredDirection = anyEdge.direction
                    } else if (anyPath != null) {
                        val (newLine, path) = anyPath
                        if (curLine != null && curLine != newLine) {
                            out.add(buildLineSwitchEvent(curLine, newLine, prevStnId, entry.utcEpochMs, entry.elapsedRealtimeNs, "gps_interchange_line_switch"))
                        }
                        activeLineCode = newLine
                        inferredDirection = network.getEdge(newLine, path[0], path[1])?.direction
                        if (path.size > 2) {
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
                    } else {
                        // Disjoint line switch (e.g., walked out to a different line's station)
                        val stnLines = network.linesForStation(stn.stationId)
                        if (stnLines.size == 1 && stnLines.first() != curLine) {
                            val newLine = stnLines.first()
                            if (curLine != null) {
                                out.add(buildLineSwitchEvent(curLine, newLine, stn.stationId, entry.utcEpochMs, entry.elapsedRealtimeNs, "gps_disjoint_line_switch"))
                            }
                            activeLineCode = newLine
                            inferredDirection = null
                        }
                    }
                }
            }
        } else if (activeLineCode == null) {
            val stnLines = network.linesForStation(stn.stationId)
            if (stnLines.size == 1) {
                activeLineCode = stnLines.first()
            }
        }

        val (conf, score) = scoreConfidence(bestCpaAccM, bestDistM, arrivalEmitted, activeUsedGnss)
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
                    detectionMethod = if (activeUsedGnss) "gps_cpa_interpolation" else "network_provider_cpa",
                    supportingEvidenceJson = """{"closest_distance_m":${"%.2f".format(bestDistM)},"gps":$activeUsedGnss}""",
                    confidenceLevel = conf,
                    confidenceScore = score,
                    gpsAvailable = activeUsedGnss,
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
                    detectionMethod = if (activeUsedGnss) "gps_speed_no_dwell" else "network_provider_passage",
                    supportingEvidenceJson = """{"closest_distance_m":${"%.2f".format(bestDistM)},"gps":$activeUsedGnss}""",
                    confidenceLevel = conf,
                    confidenceScore = score,
                    gpsAvailable = activeUsedGnss,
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
                    timestampUncertaintyS = if (activeUsedGnss) 1.0 else 3.0,
                    detectionMethod = if (activeUsedGnss) "gps_speed_departure" else "network_provider_departure",
                    supportingEvidenceJson = """{"speed_mps":${dep.speedMps ?: 0.0}}""",
                    confidenceLevel = conf,
                    confidenceScore = score,
                    gpsAvailable = activeUsedGnss,
                    algorithmVersion = ALGORITHM_VERSION
                )
            )
        }

        lastStationId = stn.stationId
        activeStation = null
        entryFix = null
        activeUsedGnss = true
        bestDistM = Double.POSITIVE_INFINITY
        bestCpaUtcMs = null
        bestCpaNs = null
        bestCpaUncertaintyS = null
        bestCpaAccM = null
        stationaryStartFix = null
        arrivalEmitted = false
        pendingDepartureFix = null
        consecutiveDepartureFixes = 0
        departureFix = null
        return out
    }

    private fun scoreConfidence(
        accM: Double?,
        minDistM: Double,
        hasStop: Boolean,
        usedGnss: Boolean = true
    ): Pair<DetectionConfidence, Double> {
        val acc = accM ?: 25.0
        var score = 1.0 - minOf(0.45, acc / 80.0) - minOf(0.35, minDistM / 250.0)
        if (hasStop) score = minOf(0.99, score + 0.08)
        if (!usedGnss) score = minOf(0.82, score)
        score = score.coerceIn(0.10, 0.99)
        val level = when {
            usedGnss && acc <= 25.0 && minDistM <= 65.0 -> DetectionConfidence.HIGH
            minDistM <= 110.0 -> DetectionConfidence.PROBABLE
            else -> DetectionConfidence.AMBIGUOUS
        }
        return level to score
    }
}
