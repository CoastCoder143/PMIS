package org.pmis.storage

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.time.Instant

/**
 * Exports local journeys to open formats (CSV, JSON, GeoJSON, GPX, SQLite copy) under app files/exports.
 */
object JourneyExporter {
    fun exportJourney(context: Context, dbHelper: PmisDatabaseHelper, journeyId: String): List<File> {
        val exportDir = File(context.filesDir, "exports/$journeyId").apply { mkdirs() }
        val db = dbHelper.readableDatabase
        val files = mutableListOf<File>()

        // 1. Locations CSV + GeoJSON + GPX
        val locCsv = File(exportDir, "${journeyId}_locations.csv")
        val gjFeatures = JSONArray()
        val gpxPoints = StringBuilder()
        val locSb = StringBuilder("utc_epoch_ms,elapsed_realtime_ns,fix_age_s,latitude,longitude,accuracy_m,speed_mps,provider\n")

        db.rawQuery(
            "SELECT utc_epoch_ms, elapsed_realtime_ns, fix_age_s, latitude, longitude, accuracy_m, speed_mps, provider FROM location_observations WHERE journey_id = ? ORDER BY elapsed_realtime_ns ASC",
            arrayOf(journeyId)
        ).use { c ->
            while (c.moveToNext()) {
                val u = c.getLong(0)
                val e = c.getLong(1)
                val age = c.getDouble(2)
                val lat = c.getDouble(3)
                val lon = c.getDouble(4)
                val acc = if (c.isNull(5)) "" else c.getDouble(5).toString()
                val spd = if (c.isNull(6)) "" else c.getDouble(6).toString()
                val prov = c.getString(7)
                locSb.append("$u,$e,$age,$lat,$lon,$acc,$spd,$prov\n")

                val feat = JSONObject().apply {
                    put("type", "Feature")
                    put("geometry", JSONObject().apply {
                        put("type", "Point")
                        put("coordinates", JSONArray(listOf(lon, lat)))
                    })
                    put("properties", JSONObject().apply {
                        put("utc_epoch_ms", u)
                        put("elapsed_realtime_ns", e)
                        put("accuracy_m", acc)
                        put("speed_mps", spd)
                    })
                }
                gjFeatures.put(feat)
                gpxPoints.append("""      <trkpt lat="$lat" lon="$lon"><time>${Instant.ofEpochMilli(u)}</time></trkpt>""" + "\n")
            }
        }
        locCsv.writeText(locSb.toString(), Charsets.UTF_8)
        files.add(locCsv)

        val gjFile = File(exportDir, "$journeyId.geojson")
        gjFile.writeText(
            JSONObject().apply {
                put("type", "FeatureCollection")
                put("features", gjFeatures)
            }.toString(2),
            Charsets.UTF_8
        )
        files.add(gjFile)

        val gpxFile = File(exportDir, "$journeyId.gpx")
        gpxFile.writeText(
            """<?xml version="1.0" encoding="UTF-8"?>
<gpx version="1.1" creator="PMIS-Android" xmlns="http://www.topografix.com/GPX/1/1">
  <trk><name>$journeyId</name><trkseg>
$gpxPoints  </trkseg></trk>
</gpx>
""",
            Charsets.UTF_8
        )
        files.add(gpxFile)

        // 2. Detected events CSV
        val evCsv = File(exportDir, "${journeyId}_events.csv")
        val evSb = StringBuilder("station_id,event_type,event_utc_ms,event_elapsed_ns,confidence_level,confidence_score,detection_method\n")
        db.rawQuery(
            "SELECT station_id, event_type, event_utc_ms, event_elapsed_ns, confidence_level, confidence_score, detection_method FROM detected_events WHERE journey_id = ? ORDER BY event_elapsed_ns ASC",
            arrayOf(journeyId)
        ).use { c ->
            while (c.moveToNext()) {
                evSb.append("${c.getString(0) ?: ""},${c.getString(1)},${c.getLong(2)},${c.getLong(3)},${c.getString(4)},${c.getDouble(5)},${c.getString(6)}\n")
            }
        }
        evCsv.writeText(evSb.toString(), Charsets.UTF_8)
        files.add(evCsv)

        // 2b. Passive Wi-Fi observations CSV
        val wifiCsv = File(exportDir, "${journeyId}_wifi.csv")
        val wifiSb = StringBuilder("utc_epoch_ms,elapsed_realtime_ns,bssid,ssid,rssi_dbm,frequency_mhz,channel_width_mhz\n")
        db.rawQuery(
            "SELECT utc_epoch_ms, elapsed_realtime_ns, bssid, ssid, rssi_dbm, frequency_mhz, channel_width_mhz FROM wifi_observations WHERE journey_id = ? ORDER BY elapsed_realtime_ns ASC",
            arrayOf(journeyId)
        ).use { c ->
            while (c.moveToNext()) {
                val ssidClean = (if (c.isNull(3)) "" else c.getString(3)).replace(",", ";").replace("\n", " ")
                val freq = if (c.isNull(5)) "" else c.getInt(5).toString()
                val bw = if (c.isNull(6)) "" else c.getInt(6).toString()
                wifiSb.append("${c.getLong(0)},${c.getLong(1)},${c.getString(2)},$ssidClean,${c.getInt(4)},$freq,$bw\n")
            }
        }
        wifiCsv.writeText(wifiSb.toString(), Charsets.UTF_8)
        files.add(wifiCsv)

        // 2c. Cellular CellInfo observations CSV
        val cellCsv = File(exportDir, "${journeyId}_cell.csv")
        val cellSb = StringBuilder("utc_epoch_ms,elapsed_realtime_ns,radio_type,is_registered,mcc,mnc,ci,pci,tac,earfcn,rsrp_dbm,rsrq_db,rssnr_db,rssi_dbm,timing_advance\n")
        db.rawQuery(
            "SELECT utc_epoch_ms, elapsed_realtime_ns, radio_type, is_registered, mcc, mnc, ci, pci, tac, earfcn, rsrp_dbm, rsrq_db, rssnr_db, rssi_dbm, timing_advance FROM cell_observations WHERE journey_id = ? ORDER BY elapsed_realtime_ns ASC",
            arrayOf(journeyId)
        ).use { c ->
            while (c.moveToNext()) {
                fun opt(idx: Int): String = if (c.isNull(idx)) "" else c.getString(idx)
                cellSb.append(
                    "${c.getLong(0)},${c.getLong(1)},${c.getString(2)},${c.getInt(3)},${opt(4)},${opt(5)},${opt(6)},${opt(7)},${opt(8)},${opt(9)},${opt(10)},${opt(11)},${opt(12)},${opt(13)},${opt(14)}\n"
                )
            }
        }
        cellCsv.writeText(cellSb.toString(), Charsets.UTF_8)
        files.add(cellCsv)

        // 3. SQLite snapshot copy
        val dbSrc = context.getDatabasePath(PmisDatabaseHelper.DB_NAME)
        if (dbSrc.exists()) {
            val dbCopy = File(exportDir, PmisDatabaseHelper.DB_NAME)
            dbSrc.copyTo(dbCopy, overwrite = true)
            files.add(dbCopy)
        }
        return files
    }
}
