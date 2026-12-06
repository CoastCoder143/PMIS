package org.pmis.modules.mrt

import org.pmis.core.CellObservation
import org.pmis.core.GeoMath

data class OfflineCellRecord(
    val radio: String,
    val mnc: Int,
    val tac: Int,
    val ci: Long,
    val pci: Int?,
    val lat: Double,
    val lon: Double,
    val rangeM: Int,
    val samples: Int,
    val nearestMrtStationId: String?,
    val nearestMrtDistM: Int?
)

data class OfflineCellEstimate(
    val latitude: Double,
    val longitude: Double,
    val estimatedRadiusM: Int,
    val matchedTowers: Int,
    val nearestStationId: String?,
    val nearestStationName: String?,
    val nearestStationDistM: Double?
)

/**
 * Fast O(1) offline Singapore (MCC 525) OpenCelliD cell-tower geolocator.
 *
 * Data attribution: Cell tower data from OpenCellID (https://opencellid.org),
 * licensed under CC BY-SA 4.0 (https://creativecommons.org/licenses/by-sa/4.0/).
 */
class OfflineCellTowerLookup(
    records: List<OfflineCellRecord>,
    private val network: MrtNetworkGraph? = null
) {
    // Primary index: "mnc:ci" -> record (LTE CI / UMTS CID / GSM CID)
    private val byMncCi = HashMap<String, OfflineCellRecord>(records.size * 2)
    // Secondary fallback: "mnc:tac:pci" -> records (when CI is masked or unavailable)
    private val byMncTacPci = HashMap<String, MutableList<OfflineCellRecord>>()

    val towerCount: Int = records.size

    init {
        for (r in records) {
            val key = "${r.mnc}:${r.ci}"
            val prev = byMncCi[key]
            if (prev == null || r.samples > prev.samples) {
                byMncCi[key] = r
            }
            if (r.pci != null && r.pci >= 0 && r.tac >= 0) {
                val pKey = "${r.mnc}:${r.tac}:${r.pci}"
                byMncTacPci.getOrPut(pKey) { ArrayList(2) }.add(r)
            }
        }
    }

    fun lookup(obs: CellObservation): OfflineCellRecord? {
        val mnc = obs.mnc?.toIntOrNull() ?: return null
        if (obs.mcc != null && obs.mcc != "525") return null
        val ci = obs.ci
        if (ci != null) {
            val exact = byMncCi["$mnc:$ci"]
            if (exact != null) return exact
        }
        val tac = obs.tac
        val pci = obs.pci
        if (tac != null && pci != null) {
            val list = byMncTacPci["$mnc:$tac:$pci"]
            if (!list.isNullOrEmpty()) {
                return list.maxByOrNull { it.samples }
            }
        }
        return null
    }

    fun locate(observations: List<CellObservation>): OfflineCellEstimate? {
        if (observations.isEmpty() || towerCount == 0) return null
        var weightSum = 0.0
        var latSum = 0.0
        var lonSum = 0.0
        var minRange = Int.MAX_VALUE
        var matched = 0

        for (obs in observations) {
            val rec = lookup(obs) ?: continue
            val rsrp = (obs.rsrpDbm ?: obs.rssiDbm ?: -105).coerceIn(-130, -55)
            // Stronger signal & tighter range get higher weight
            val sigWeight = ((rsrp + 135).toDouble() / 80.0).coerceIn(0.1, 1.2)
            val rangeWeight = 1.0 / (rec.rangeM.coerceIn(100, 3000) / 300.0)
            val regWeight = if (obs.isRegistered) 1.5 else 0.8
            val w = sigWeight * rangeWeight * regWeight
            weightSum += w
            latSum += rec.lat * w
            lonSum += rec.lon * w
            if (rec.rangeM < minRange) minRange = rec.rangeM
            matched++
        }
        if (matched == 0 || weightSum <= 0.0) return null

        val lat = latSum / weightSum
        val lon = lonSum / weightSum
        val nearest = network?.nearestStationAnyLine(lat, lon)
        return OfflineCellEstimate(
            latitude = lat,
            longitude = lon,
            estimatedRadiusM = minRange.coerceIn(100, 3000),
            matchedTowers = matched,
            nearestStationId = nearest?.first?.stationId,
            nearestStationName = nearest?.first?.stationName,
            nearestStationDistM = nearest?.second
        )
    }
}
