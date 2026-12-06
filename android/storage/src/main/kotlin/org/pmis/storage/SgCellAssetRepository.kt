package org.pmis.storage

import android.content.Context
import org.pmis.modules.mrt.MrtNetworkGraph
import org.pmis.modules.mrt.OfflineCellRecord
import org.pmis.modules.mrt.OfflineCellTowerLookup
import java.io.BufferedReader
import java.io.InputStreamReader
import java.util.zip.GZIPInputStream

/**
 * Loads the compact offline Singapore (MCC 525) OpenCelliD lookup CSV.GZ bundled in assets.
 */
object SgCellAssetRepository {
    fun loadLookup(
        context: Context,
        network: MrtNetworkGraph? = null,
        assetName: String = "sg_cell_towers_mcc525.csv.gz"
    ): OfflineCellTowerLookup {
        val records = ArrayList<OfflineCellRecord>(8192)
        try {
            context.assets.open(assetName).use { raw ->
                GZIPInputStream(raw).use { gz ->
                    BufferedReader(InputStreamReader(gz, Charsets.UTF_8)).use { br ->
                        br.readLine() // skip header
                        var line = br.readLine()
                        while (line != null) {
                            val parts = line.split(',')
                            if (parts.size >= 9) {
                                val mnc = parts[1].toIntOrNull()
                                val tac = parts[2].toIntOrNull() ?: -1
                                val ci = parts[3].toLongOrNull()
                                val pci = parts[4].toIntOrNull()
                                val lat = parts[5].toDoubleOrNull()
                                val lon = parts[6].toDoubleOrNull()
                                val rangeM = parts[7].toIntOrNull() ?: 500
                                val samples = parts[8].toIntOrNull() ?: 1
                                if (mnc != null && ci != null && lat != null && lon != null) {
                                    records.add(
                                        OfflineCellRecord(
                                            radio = parts[0],
                                            mnc = mnc,
                                            tac = tac,
                                            ci = ci,
                                            pci = pci,
                                            lat = lat,
                                            lon = lon,
                                            rangeM = rangeM,
                                            samples = samples,
                                            nearestMrtStationId = parts.getOrNull(9)?.takeIf { it.isNotBlank() },
                                            nearestMrtDistM = parts.getOrNull(10)?.toIntOrNull()
                                        )
                                    )
                                }
                            }
                            line = br.readLine()
                        }
                    }
                }
            }
        } catch (_: Exception) {
            // Gracefully return empty lookup if asset is absent
        }
        return OfflineCellTowerLookup(records, network)
    }
}
