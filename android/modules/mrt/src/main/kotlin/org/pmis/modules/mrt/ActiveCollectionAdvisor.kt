package org.pmis.modules.mrt

/**
 * Advises live active-learning collection so PMIS stays silent at well-mapped stations
 * (>= [minWifiApsPerStation] stationary APs OR Wi-Fi-dead tunnels with >= [minCellTowersFallback]
 * repeat-verified cell towers) and triggers extra Wi-Fi scans + gentle user prompts only when
 * approaching/stopped at under-mapped stations along the active MRT line.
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
    private val minWifiApsPerStation: Int = 3,
    private val minCellTowersFallback: Int = 2,
    private val minCellSamplesFallback: Int = 2
) {
    fun evaluate(
        activeLineCode: String?,
        currentOrNextStationId: String?,
        apCountLookup: (String) -> Int
    ): ActiveCollectionAdvice = evaluate(
        activeLineCode = activeLineCode,
        currentOrNextStationId = currentOrNextStationId,
        apCountLookup = apCountLookup,
        cellTowerLookup = { 0 },
        cellMaxSamplesLookup = { 0 }
    )

    fun evaluate(
        activeLineCode: String?,
        currentOrNextStationId: String?,
        apCountLookup: (String) -> Int,
        cellTowerLookup: (String) -> Int,
        cellMaxSamplesLookup: (String) -> Int
    ): ActiveCollectionAdvice {
        fun isMapped(sid: String): Boolean {
            if (apCountLookup(sid) >= minWifiApsPerStation) return true
            return cellTowerLookup(sid) >= minCellTowersFallback &&
                cellMaxSamplesLookup(sid) >= minCellSamplesFallback
        }

        val lineStations = if (!activeLineCode.isNullOrBlank()) {
            network.operationalStationsOnLine(activeLineCode)
        } else {
            emptyList()
        }
        val mapped = lineStations.count { isMapped(it.stationId) }
        val underMapped = lineStations
            .filter { !isMapped(it.stationId) }
            .map { it.stationId }

        val targetStn = currentOrNextStationId?.let { network.stations[it] }
        val targetApCount = targetStn?.let { apCountLookup(it.stationId) } ?: 0
        val needsData = targetStn != null && !isMapped(targetStn.stationId)
        val prompt = if (needsData) {
            "★ Needs Wi-Fi map: ${targetStn!!.stationId} ${targetStn.stationName} ($targetApCount/$minWifiApsPerStation APs) — tap Confirm Next when stopped"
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
