package org.pmis.modules.mrt

/**
 * Advises live active-learning collection so PMIS stays silent at well-mapped stations
 * (>= [minWifiApsPerStation] stationary APs) and triggers extra Wi-Fi scans + gentle user prompts
 * only when approaching/stopped at under-mapped stations along the active MRT line.
 */
data class ActiveCollectionAdvice(
    val activeLineCode: String?,
    val mappedStations: Int,
    val totalLineStations: Int,
    val nextStationNeedsData: Boolean,
    val targetStationId: String?,
    val targetStationName: String?,
    val targetStationApCount: Int,
    val underMappedPreview: List<String>,
    val promptMessage: String?
)

class ActiveCollectionAdvisor(
    private val network: MrtNetworkGraph,
    private val minWifiApsPerStation: Int = 3
) {
    fun evaluate(
        activeLineCode: String?,
        currentOrNextStationId: String?,
        apCountLookup: (String) -> Int
    ): ActiveCollectionAdvice {
        val lineStations = if (!activeLineCode.isNullOrBlank()) {
            network.operationalStationsOnLine(activeLineCode)
        } else {
            emptyList()
        }
        val mapped = lineStations.count { apCountLookup(it.stationId) >= minWifiApsPerStation }
        val underMapped = lineStations
            .filter { apCountLookup(it.stationId) < minWifiApsPerStation }
            .map { it.stationId }

        val targetStn = currentOrNextStationId?.let { network.stations[it] }
        val targetApCount = targetStn?.let { apCountLookup(it.stationId) } ?: 0
        val needsData = targetStn != null && targetApCount < minWifiApsPerStation
        val prompt = if (needsData && targetStn != null) {
            "★ Needs Wi-Fi map: ${targetStn.stationId} ${targetStn.stationName} ($targetApCount/$minWifiApsPerStation APs) — tap Confirm Next when stopped"
        } else {
            null
        }

        return ActiveCollectionAdvice(
            activeLineCode = activeLineCode,
            mappedStations = mapped,
            totalLineStations = lineStations.size,
            nextStationNeedsData = needsData,
            targetStationId = targetStn?.stationId,
            targetStationName = targetStn?.stationName,
            targetStationApCount = targetApCount,
            underMappedPreview = underMapped.take(3),
            promptMessage = prompt
        )
    }
}
