package org.pmis.storage

import android.content.Context
import org.json.JSONObject
import org.pmis.core.MrtEdge
import org.pmis.core.MrtLine
import org.pmis.core.MrtMembership
import org.pmis.core.MrtStation
import org.pmis.modules.mrt.MrtNetworkGraph

/**
 * Loads the verified offline MRT network graph bundled in assets/mrt_network.json.
 */
object MrtAssetRepository {
    fun loadNetwork(context: Context, assetName: String = "mrt_network.json"): MrtNetworkGraph {
        val raw = context.assets.open(assetName).bufferedReader(Charsets.UTF_8).use { it.readText() }
        val root = JSONObject(raw)

        val lines = mutableMapOf<String, MrtLine>()
        val linesArr = root.getJSONArray("lines")
        for (i in 0 until linesArr.length()) {
            val o = linesArr.getJSONObject(i)
            val l = MrtLine(
                lineCode = o.getString("line_code"),
                lineName = o.getString("line_name"),
                operator = o.getString("operator"),
                isCircular = o.getBoolean("is_circular"),
                hasBranches = o.getBoolean("has_branches"),
                operationalStatus = o.getString("operational_status")
            )
            lines[l.lineCode] = l
        }

        val stations = mutableMapOf<String, MrtStation>()
        val stnArr = root.getJSONArray("stations")
        for (i in 0 until stnArr.length()) {
            val o = stnArr.getJSONObject(i)
            val s = MrtStation(
                stationId = o.getString("station_id"),
                stationName = o.getString("station_name"),
                stationCodes = o.getString("station_codes"),
                latitude = o.getDouble("latitude"),
                longitude = o.getDouble("longitude"),
                elevationType = o.getString("elevation_type"),
                operationalStatus = o.getString("operational_status"),
                isInterchange = o.getBoolean("is_interchange")
            )
            stations[s.stationId] = s
        }

        val memberships = mutableListOf<MrtMembership>()
        val memArr = root.getJSONArray("memberships")
        for (i in 0 until memArr.length()) {
            val o = memArr.getJSONObject(i)
            memberships.add(
                MrtMembership(
                    stationId = o.getString("station_id"),
                    lineCode = o.getString("line_code"),
                    stationCode = o.getString("station_code"),
                    sequenceIndex = if (o.isNull("sequence_index")) null else o.getInt("sequence_index"),
                    branchName = o.getString("branch_name")
                )
            )
        }

        val edges = mutableListOf<MrtEdge>()
        val edgeArr = root.getJSONArray("edges")
        for (i in 0 until edgeArr.length()) {
            val o = edgeArr.getJSONObject(i)
            edges.add(
                MrtEdge(
                    lineCode = o.getString("line_code"),
                    branchName = o.getString("branch_name"),
                    direction = o.getString("direction"),
                    fromStationId = o.getString("from_station_id"),
                    toStationId = o.getString("to_station_id"),
                    distanceMeters = o.getDouble("distance_m"),
                    bearingDeg = o.getDouble("bearing_deg")
                )
            )
        }

        return MrtNetworkGraph(lines, stations, edges, memberships)
    }
}
