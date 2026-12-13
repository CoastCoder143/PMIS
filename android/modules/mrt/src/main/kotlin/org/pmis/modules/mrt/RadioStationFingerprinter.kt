package org.pmis.modules.mrt

import org.pmis.core.CellFingerprintEntry
import org.pmis.core.CellObservation
import org.pmis.core.DetectedStationEvent
import org.pmis.core.DetectionConfidence
import org.pmis.core.WifiFingerprintEntry
import org.pmis.core.WifiObservation
import java.util.Locale
import kotlin.math.abs

data class RadioFingerprintConfig(
    val wifiBufferWindowNs: Long = 45_000_000_000L,
    val cellBufferWindowNs: Long = 30_000_000_000L,
    val anchorLookbackNs: Long = 25_000_000_000L,
    val postAnchorTailNs: Long = 30_000_000_000L,
    val minLearnWifiRssiDbm: Int = -88,
    val matchCooldownNs: Long = 120_000_000_000L,
    val minWifiOnlyScore: Double = 1.6,
    val minCombinedScore: Double = 1.4,
    val minCellOnlyScore: Double = 1.8,
    val fixedInfraWifiWeight: Double = 1.35
)

data class RadioMatchResult(
    val stationId: String,
    val stationName: String,
    val score: Double,
    val wifiMatchedAps: Int,
    val cellMatchedTowers: Int,
    val event: DetectedStationEvent
)

/**
 * Self-learning offline Wi-Fi BSSID + Cellular CellInfo station fingerprinter & matcher.
 *
 * Algorithm ID: radio_fp_v1.2.0
 * - Learns stationary Wi-Fi APs & Cell towers whenever a station is anchored during confirmed stops.
 * - Filters out locally administered (randomized) MACs, mobile hotspots, dashcams, and invalid
 *   neighbor cells while boosting fixed transit/public infrastructure APs (e.g. Wireless@SGx).
 * - Matches live passive Wi-Fi + Cellular scans against learned fingerprints to identify MRT
 *   stations without GPS (underground tunnels & shielded viaduct carriages).
 */
class RadioStationFingerprinter(
    private val network: MrtNetworkGraph,
    initialWifiFingerprints: List<WifiFingerprintEntry> = emptyList(),
    initialCellFingerprints: List<CellFingerprintEntry> = emptyList(),
    private val config: RadioFingerprintConfig = RadioFingerprintConfig(),
    private val onPersistWifi: ((String, List<WifiObservation>) -> Unit)? = null,
    private val onPersistCell: ((String, List<CellObservation>) -> Unit)? = null
) {
    companion object {
        const val ALGORITHM_VERSION = "radio_fp_v1.2.0"
        private val HOTSPOT_SSID_KEYWORDS = listOf(
            "iphone", "galaxy", "pixel", "androidap", "androidshare",
            "redmi", "oneplus", "hotspot", "poco", "xiaomi", "oppo", "vivo", "realme", "ipad",
            "huawei", "honor", "nothing phone", "carplay", "direct-"
        )
        private val DASHCAM_SSID_KEYWORDS = listOf(
            "blackvue", "z380pro", "70mai", "ddpai", "thinkware",
            "iroad", "viofo", "marbella", "garmin dash", "dashcam", "nextbase", "transcend_dp"
        )
        private val FIXED_INFRA_SSID_KEYWORDS = listOf(
            "wireless@sgx", "wireless@sg", "smrt", "sbs transit", "sbst", "lta", "mrt"
        )

        /** Returns true if the IEEE 802.11 BSSID has the locally-administered bit (0x02) set. */
        fun isLocallyAdministeredMac(bssid: String?): Boolean {
            val firstByte = bssid?.trim()?.substringBefore(':')?.toIntOrNull(16) ?: return false
            return (firstByte and 0x02) != 0
        }

        fun isLikelyHotspotSsid(ssid: String?): Boolean {
            if (ssid.isNullOrBlank()) return false
            val low = ssid.lowercase(Locale.US)
            return HOTSPOT_SSID_KEYWORDS.any { low.contains(it) }
        }

        fun isLikelyDashcamSsid(ssid: String?): Boolean {
            if (ssid.isNullOrBlank()) return false
            val low = ssid.lowercase(Locale.US)
            return DASHCAM_SSID_KEYWORDS.any { low.contains(it) }
        }

        fun isFixedInfrastructureSsid(ssid: String?): Boolean {
            if (ssid.isNullOrBlank()) return false
            val low = ssid.lowercase(Locale.US)
            return FIXED_INFRA_SSID_KEYWORDS.any { low.contains(it) }
        }

        fun isExcludedWifiAp(bssid: String?, ssid: String?): Boolean {
            return bssid.isNullOrBlank() ||
                isLocallyAdministeredMac(bssid) ||
                isLikelyHotspotSsid(ssid) ||
                isLikelyDashcamSsid(ssid)
        }
    }

    private data class MutableWifiFp(
        val bssid: String,
        val stationId: String,
        var ssid: String?,
        var sampleCount: Int,
        var avgRssiDbm: Double,
        var maxRssiDbm: Int
    )

    private data class MutableCellFp(
        val cellKey: String,
        val stationId: String,
        val radioType: String,
        var sampleCount: Int,
        var avgRsrpDbm: Double,
        var maxRsrpDbm: Int
    )

    // bssid -> (stationId -> fp)
    private val wifiIndex = HashMap<String, MutableMap<String, MutableWifiFp>>()
    private val mobileHotspotBssids = HashSet<String>()
    private val stationWifiCounts = HashMap<String, Int>()
    private val stationCellCounts = HashMap<String, Int>()
    private val stationCellMaxSamples = HashMap<String, Int>()

    // cellKey -> (stationId -> fp)
    private val cellIndex = HashMap<String, MutableMap<String, MutableCellFp>>()

    private val recentWifi = ArrayList<WifiObservation>()
    private val recentCell = ArrayList<CellObservation>()

    // Post-anchor learning tail so scans arriving shortly after a confirmation are also learned
    private var activeAnchorStationId: String? = null
    private var activeAnchorUntilNs: Long = 0L

    private var lastMatchedStationId: String? = null
    private var lastMatchElapsedNs: Long = 0L

    @Volatile
    var learnedStationCount: Int = 0
        private set

    @Volatile
    var learnedWifiApCount: Int = 0
        private set

    @Volatile
    var learnedCellTowerCount: Int = 0
        private set

    @Volatile
    var lastMatchedStationName: String? = null
        private set

    @Volatile
    var radioMatchCount: Int = 0
        private set

    init {
        for (fp in initialWifiFingerprints) {
            val b = fp.bssid.lowercase(Locale.US)
            if (isExcludedWifiAp(b, fp.ssid)) continue
            if (fp.isMobileHotspot) {
                mobileHotspotBssids.add(b)
            }
            val map = wifiIndex.getOrPut(b) { HashMap() }
            map[fp.stationId] = MutableWifiFp(
                bssid = b,
                stationId = fp.stationId,
                ssid = fp.ssid,
                sampleCount = fp.sampleCount,
                avgRssiDbm = fp.avgRssiDbm,
                maxRssiDbm = fp.maxRssiDbm
            )
            if (map.size >= 2) {
                mobileHotspotBssids.add(b)
            }
        }
        for (fp in initialCellFingerprints) {
            if (!CellObservation.isValidCellKey(fp.cellKey)) continue
            val map = cellIndex.getOrPut(fp.cellKey) { HashMap() }
            map[fp.stationId] = MutableCellFp(
                cellKey = fp.cellKey,
                stationId = fp.stationId,
                radioType = fp.radioType,
                sampleCount = fp.sampleCount,
                avgRsrpDbm = fp.avgRsrpDbm,
                maxRsrpDbm = fp.maxRsrpDbm
            )
        }
        recomputeCounts()
    }

    fun isLikelyHotspotSsid(ssid: String?): Boolean = Companion.isLikelyHotspotSsid(ssid)

    fun clearActiveAnchor() {
        activeAnchorStationId = null
        activeAnchorUntilNs = 0L
    }

    /** Returns count of clean stationary non-hotspot Wi-Fi APs currently indexed for [stationId]. */
    fun wifiApCountForStation(stationId: String): Int = stationWifiCounts[stationId] ?: 0

    /** Returns count of valid cellular towers currently indexed for [stationId]. */
    fun cellTowerCountForStation(stationId: String): Int = stationCellCounts[stationId] ?: 0

    /** Returns max sample count of any cellular tower indexed for [stationId] (proxy for repeat visits). */
    fun cellMaxSamplesForStation(stationId: String): Int = stationCellMaxSamples[stationId] ?: 0

    /**
     * Anchor a known station (from GPS arrival, manual confirm, or boarding selection) so nearby
     * Wi-Fi BSSIDs and Cellular towers are learned offline.
     */
    fun anchorStation(stationId: String, elapsedNs: Long) {
        if (network.stations[stationId] == null) return
        activeAnchorStationId = stationId
        activeAnchorUntilNs = elapsedNs + config.postAnchorTailNs

        val minNs = elapsedNs - config.anchorLookbackNs
        val wifiSnap = recentWifi.filter {
            it.elapsedRealtimeNs in minNs..elapsedNs && it.rssiDbm >= config.minLearnWifiRssiDbm
        }
        val cellSnap = recentCell.filter { it.elapsedRealtimeNs in minNs..elapsedNs }
        learnBatch(stationId, wifiSnap, cellSnap)
    }

    fun ingestWifi(
        batch: List<WifiObservation>,
        activeLineCode: String?,
        lastStationId: String?,
        isImuStopped: Boolean
    ): RadioMatchResult? {
        if (batch.isEmpty()) return null
        val latestNs = batch.maxOf { it.elapsedRealtimeNs }
        recentWifi.addAll(batch)
        pruneBuffers(latestNs)

        val anchorStn = activeAnchorStationId
        if (anchorStn != null && latestNs <= activeAnchorUntilNs) {
            val learnable = batch.filter { it.rssiDbm >= config.minLearnWifiRssiDbm }
            if (learnable.isNotEmpty()) {
                learnBatch(anchorStn, learnable, emptyList())
            }
        }
        return evaluateMatch(latestNs, batch.maxOf { it.utcEpochMs }, activeLineCode, lastStationId, isImuStopped)
    }

    fun ingestCell(
        batch: List<CellObservation>,
        activeLineCode: String?,
        lastStationId: String?,
        isImuStopped: Boolean
    ): RadioMatchResult? {
        if (batch.isEmpty()) return null
        val latestNs = batch.maxOf { it.elapsedRealtimeNs }
        recentCell.addAll(batch)
        pruneBuffers(latestNs)

        val anchorStn = activeAnchorStationId
        if (anchorStn != null && latestNs <= activeAnchorUntilNs) {
            learnBatch(anchorStn, emptyList(), batch)
        }
        return evaluateMatch(latestNs, batch.maxOf { it.utcEpochMs }, activeLineCode, lastStationId, isImuStopped)
    }

    private fun learnBatch(
        stationId: String,
        wifiObs: List<WifiObservation>,
        cellObs: List<CellObservation>
    ) {
        val validWifi = wifiObs.filter { !isExcludedWifiAp(it.bssid, it.ssid) }
        if (validWifi.isNotEmpty()) {
            val byBssid = validWifi.groupBy { it.bssid.lowercase(Locale.US) }
            for ((bssid, list) in byBssid) {
                val map = wifiIndex.getOrPut(bssid) { HashMap() }
                val batchAvg = list.map { it.rssiDbm }.average()
                val batchMax = list.maxOf { it.rssiDbm }
                val ssid = list.firstNotNullOfOrNull { it.ssid?.takeIf { s -> s.isNotBlank() } }
                val existing = map[stationId]
                if (existing == null) {
                    map[stationId] = MutableWifiFp(bssid, stationId, ssid, 1, batchAvg, batchMax)
                } else {
                    val n = existing.sampleCount + 1
                    existing.avgRssiDbm = (existing.avgRssiDbm * existing.sampleCount + batchAvg) / n
                    existing.maxRssiDbm = maxOf(existing.maxRssiDbm, batchMax)
                    existing.sampleCount = n
                    if (existing.ssid.isNullOrBlank() && ssid != null) existing.ssid = ssid
                }
                if (map.size >= 2) {
                    mobileHotspotBssids.add(bssid)
                }
            }
            onPersistWifi?.invoke(stationId, validWifi)
        }

        val validCells = cellObs.filter { it.canonicalCellKey() != null }
        if (validCells.isNotEmpty()) {
            val byKey = validCells.mapNotNull { c ->
                val k = c.canonicalCellKey() ?: return@mapNotNull null
                k to c
            }.groupBy({ it.first }, { it.second })

            for ((key, list) in byKey) {
                val map = cellIndex.getOrPut(key) { HashMap() }
                val rsrps = list.mapNotNull { it.rsrpDbm ?: it.rssiDbm }
                val batchAvg = if (rsrps.isNotEmpty()) rsrps.average() else -110.0
                val batchMax = rsrps.maxOrNull() ?: -110
                val existing = map[stationId]
                if (existing == null) {
                    map[stationId] = MutableCellFp(key, stationId, list.first().radioType, 1, batchAvg, batchMax)
                } else {
                    val n = existing.sampleCount + 1
                    existing.avgRsrpDbm = (existing.avgRsrpDbm * existing.sampleCount + batchAvg) / n
                    existing.maxRsrpDbm = maxOf(existing.maxRsrpDbm, batchMax)
                    existing.sampleCount = n
                }
            }
            onPersistCell?.invoke(stationId, validCells)
        }

        if (validWifi.isNotEmpty() || validCells.isNotEmpty()) {
            recomputeCounts()
        }
    }

    private fun pruneBuffers(nowNs: Long) {
        val wifiCut = nowNs - config.wifiBufferWindowNs
        recentWifi.removeAll { it.elapsedRealtimeNs < wifiCut }
        val cellCut = nowNs - config.cellBufferWindowNs
        recentCell.removeAll { it.elapsedRealtimeNs < cellCut }
    }

    private fun recomputeCounts() {
        val stations = HashSet<String>()
        val perStationWifi = HashMap<String, Int>()
        var validWifi = 0
        for ((bssid, stnMap) in wifiIndex) {
            if (bssid in mobileHotspotBssids) continue
            validWifi++
            stations.addAll(stnMap.keys)
            if (stnMap.size == 1) {
                val sid = stnMap.keys.first()
                perStationWifi[sid] = (perStationWifi[sid] ?: 0) + 1
            }
        }
        var validCell = 0
        val perStationCell = HashMap<String, Int>()
        val perStationCellMax = HashMap<String, Int>()
        for ((_, stnMap) in cellIndex) {
            validCell++
            for ((sid, fp) in stnMap) {
                stations.add(sid)
                perStationCell[sid] = (perStationCell[sid] ?: 0) + 1
                perStationCellMax[sid] = maxOf(perStationCellMax[sid] ?: 0, fp.sampleCount)
            }
        }
        stationWifiCounts.clear()
        stationWifiCounts.putAll(perStationWifi)
        stationCellCounts.clear()
        stationCellCounts.putAll(perStationCell)
        stationCellMaxSamples.clear()
        stationCellMaxSamples.putAll(perStationCellMax)
        learnedWifiApCount = validWifi
        learnedCellTowerCount = validCell
        learnedStationCount = stations.size
    }

    private fun evaluateMatch(
        nowNs: Long,
        nowUtcMs: Long,
        activeLineCode: String?,
        lastStationId: String?,
        isImuStopped: Boolean
    ): RadioMatchResult? {
        if (wifiIndex.isEmpty() && cellIndex.isEmpty()) return null

        // Deduplicate latest observation per BSSID in the last 20 s and per CellKey in the last 15 s
        val wifiCut = nowNs - 20_000_000_000L
        val activeWifi = HashMap<String, WifiObservation>()
        for (w in recentWifi) {
            if (w.elapsedRealtimeNs < wifiCut) continue
            val b = w.bssid.lowercase(Locale.US)
            val prev = activeWifi[b]
            if (prev == null || w.elapsedRealtimeNs > prev.elapsedRealtimeNs) {
                activeWifi[b] = w
            }
        }

        val cellCut = nowNs - 15_000_000_000L
        val activeCell = HashMap<String, CellObservation>()
        for (c in recentCell) {
            if (c.elapsedRealtimeNs < cellCut) continue
            val k = c.canonicalCellKey() ?: continue
            val prev = activeCell[k]
            if (prev == null || c.elapsedRealtimeNs > prev.elapsedRealtimeNs) {
                activeCell[k] = c
            }
        }

        val wifiScores = HashMap<String, Double>()
        val wifiCounts = HashMap<String, Int>()
        val cellScores = HashMap<String, Double>()
        val cellCounts = HashMap<String, Int>()

        // Score stationary Wi-Fi BSSID matches
        for ((bssid, obs) in activeWifi) {
            if (bssid in mobileHotspotBssids) continue
            if (isExcludedWifiAp(bssid, obs.ssid)) continue
            val candidates = wifiIndex[bssid] ?: continue
            if (candidates.size > 1) continue
            val fp = candidates.values.first()
            // Stronger signal & closer RSSI yield higher weight; boost known fixed infrastructure APs
            val rssiBonus = ((obs.rssiDbm + 95).coerceIn(0, 45)) / 45.0 // 0..1
            val diffPenalty = (abs(obs.rssiDbm - fp.avgRssiDbm) / 30.0).coerceAtMost(0.45)
            val sampleBoost = if (fp.sampleCount >= 2) 1.15 else 1.0
            val infraBoost = if (isFixedInfrastructureSsid(obs.ssid) || isFixedInfrastructureSsid(fp.ssid)) {
                config.fixedInfraWifiWeight
            } else {
                1.0
            }
            val wScore = ((0.65 + 0.85 * rssiBonus) - diffPenalty).coerceAtLeast(0.25) * sampleBoost * infraBoost
            wifiScores[fp.stationId] = (wifiScores[fp.stationId] ?: 0.0) + wScore
            wifiCounts[fp.stationId] = (wifiCounts[fp.stationId] ?: 0) + 1
        }

        // Score Cellular tower matches weighted by inverse station fan-out (macro towers cover multiple stops)
        for ((cellKey, obs) in activeCell) {
            val candidates = cellIndex[cellKey] ?: continue
            val fanOut = candidates.size
            val specificity = 1.0 / fanOut
            val obsRsrp = (obs.rsrpDbm ?: obs.rssiDbm ?: -110).toDouble()
            for ((sid, fp) in candidates) {
                val diffPenalty = (abs(obsRsrp - fp.avgRsrpDbm) / 35.0).coerceAtMost(0.50)
                val regBoost = if (obs.isRegistered) 1.15 else 0.85
                val cScore = ((1.20 * specificity) - 0.4 * diffPenalty).coerceAtLeast(0.15) * regBoost
                cellScores[sid] = (cellScores[sid] ?: 0.0) + cScore
                cellCounts[sid] = (cellCounts[sid] ?: 0) + 1
            }
        }

        val allStations = wifiScores.keys + cellScores.keys
        if (allStations.isEmpty()) return null

        // Adjacent-station topology bonus (gentle tie-breaker, never overrides strong radio match)
        val adjacentSet = if (lastStationId != null && activeLineCode != null) {
            network.outgoingEdges(activeLineCode, lastStationId, null).map { it.toStationId }.toSet()
        } else {
            emptySet()
        }

        var bestSid: String? = null
        var bestTotal = 0.0
        var secondBest = 0.0

        for (sid in allStations) {
            val ws = wifiScores[sid] ?: 0.0
            val cs = cellScores[sid] ?: 0.0
            var total = ws + cs
            if (sid in adjacentSet) total *= 1.15
            if (isImuStopped) total *= 1.10
            if (total > bestTotal) {
                secondBest = bestTotal
                bestTotal = total
                bestSid = sid
            } else if (total > secondBest) {
                secondBest = total
            }
        }

        val winner = bestSid ?: return null
        val wCnt = wifiCounts[winner] ?: 0
        val cCnt = cellCounts[winner] ?: 0

        val passesThreshold = when {
            wCnt >= 1 && cCnt >= 1 -> bestTotal >= config.minCombinedScore
            wCnt >= 2 -> bestTotal >= config.minWifiOnlyScore
            wCnt == 1 -> {
                // Single AP allowed only if strong, stationary, non-excluded, and seen >= 2 times before
                val matchedObs = activeWifi.entries.firstOrNull { (b, obs) ->
                    b !in mobileHotspotBssids && !isExcludedWifiAp(b, obs.ssid) && wifiIndex[b]?.containsKey(winner) == true
                }
                val fp = matchedObs?.let { wifiIndex[it.key]?.get(winner) }
                matchedObs != null && fp != null && matchedObs.value.rssiDbm >= -72 && fp.sampleCount >= 2 && bestTotal >= 1.25
            }
            cCnt >= 1 -> {
                // Cell-only match requires clear winner margin (specific tower / DAS cell)
                bestTotal >= config.minCellOnlyScore && (secondBest <= 0.01 || bestTotal / secondBest >= 1.35)
            }
            else -> false
        }
        if (!passesThreshold) return null

        // Avoid spamming repeated events for the same station within cooldown or without fresh observations
        if (winner == lastMatchedStationId) {
            if ((nowNs - lastMatchElapsedNs) < config.matchCooldownNs) return null
            val hasNewerWifi = activeWifi.entries.any { (b, obs) ->
                b !in mobileHotspotBssids &&
                    !isExcludedWifiAp(b, obs.ssid) &&
                    wifiIndex[b]?.containsKey(winner) == true &&
                    obs.elapsedRealtimeNs > lastMatchElapsedNs
            }
            val hasNewerCell = activeCell.entries.any { (k, obs) ->
                cellIndex[k]?.containsKey(winner) == true &&
                    obs.elapsedRealtimeNs > lastMatchElapsedNs
            }
            if (!hasNewerWifi && !hasNewerCell) return null
        }

        val stn = network.stations[winner] ?: return null
        lastMatchedStationId = winner
        lastMatchElapsedNs = nowNs
        lastMatchedStationName = stn.stationName
        radioMatchCount++

        val (confLevel, confScore) = when {
            wCnt >= 3 || (wCnt >= 2 && cCnt >= 1) -> DetectionConfidence.HIGH to 0.88
            wCnt >= 1 || cCnt >= 2 -> DetectionConfidence.PROBABLE to 0.76
            else -> DetectionConfidence.PROBABLE to 0.65
        }
        val method = when {
            wCnt > 0 && cCnt > 0 -> "wifi_cell_fingerprint_match"
            wCnt > 0 -> "wifi_bssid_fingerprint_match"
            else -> "cell_tower_fingerprint_match"
        }
        val evidence = String.format(
            Locale.US,
            """{"score":%.2f,"wifi_matched_aps":%d,"cell_matched_towers":%d,"imu_stopped":%s,"station_name":"%s"}""",
            bestTotal,
            wCnt,
            cCnt,
            if (isImuStopped) "true" else "false",
            stn.stationName
        )
        val ev = DetectedStationEvent(
            stationId = winner,
            eventType = "radio_station_match",
            eventUtcMs = nowUtcMs,
            eventElapsedNs = nowNs,
            timestampUncertaintyS = 5.0,
            detectionMethod = method,
            supportingEvidenceJson = evidence,
            confidenceLevel = confLevel,
            confidenceScore = confScore,
            gpsAvailable = false,
            algorithmVersion = ALGORITHM_VERSION
        )
        return RadioMatchResult(
            stationId = winner,
            stationName = stn.stationName,
            score = bestTotal,
            wifiMatchedAps = wCnt,
            cellMatchedTowers = cCnt,
            event = ev
        )
    }
}
