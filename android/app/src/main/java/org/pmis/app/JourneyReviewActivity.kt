package org.pmis.app

import android.os.Bundle
import android.view.View
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import org.pmis.core.DualTimestamp
import org.pmis.storage.JourneyExporter
import org.pmis.storage.PmisDatabaseHelper
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.sqrt

class JourneyReviewActivity : AppCompatActivity() {
    private lateinit var db: PmisDatabaseHelper
    private lateinit var spinnerJourney: Spinner
    private lateinit var tvDetails: TextView
    private var journeyIds: List<String> = emptyList()
    private var selectedJourneyId: String? = null

    private val timeOnlyFmt = DateTimeFormatter.ofPattern("HH:mm:ss").withZone(ZoneId.of("Asia/Singapore"))

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_journey_review)
        db = PmisDatabaseHelper(this)
        spinnerJourney = findViewById(R.id.spinnerJourney)
        tvDetails = findViewById(R.id.tvJourneyDetails)

        reloadJourneyList()

        findViewById<Button>(R.id.btnExportJourney).setOnClickListener {
            val jid = selectedJourneyId ?: return@setOnClickListener
            val res = JourneyExporter.exportJourneyWithStatus(this, db, jid)
            val msg = if (res.publicSavedCount > 0) {
                "Exported ${res.publicSavedCount} files to ${res.publicDirLabel} (visible in My Files & Windows Explorer)"
            } else {
                "Exported ${res.internalFiles.size} files to ${res.internalFiles.firstOrNull()?.parent}"
            }
            Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
        }

        findViewById<Button>(R.id.btnDeleteJourney).setOnClickListener {
            val jid = selectedJourneyId ?: return@setOnClickListener
            db.deleteJourney(jid)
            Toast.makeText(this, "Deleted $jid", Toast.LENGTH_SHORT).show()
            reloadJourneyList()
        }
    }

    private fun reloadJourneyList() {
        journeyIds = db.listJourneyIds()
        if (journeyIds.isEmpty()) {
            selectedJourneyId = null
            spinnerJourney.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, listOf("(No journeys)"))
            tvDetails.text = "No recorded journeys yet."
            return
        }
        spinnerJourney.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, journeyIds)
        spinnerJourney.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                selectedJourneyId = journeyIds.getOrNull(position)
                tvDetails.text = selectedJourneyId?.let { renderJourneySummary(it) } ?: "No journey selected."
            }
            override fun onNothingSelected(parent: AdapterView<*>?) {}
        }
        selectedJourneyId = journeyIds.first()
        tvDetails.text = renderJourneySummary(selectedJourneyId!!)
    }

    private fun countForJourney(table: String, journeyId: String): Long {
        db.readableDatabase.rawQuery("SELECT COUNT(*) FROM $table WHERE journey_id = ?", arrayOf(journeyId)).use { c ->
            return if (c.moveToFirst()) c.getLong(0) else 0L
        }
    }

    private fun fmtTime(utcMs: Long?): String {
        if (utcMs == null) return "--:--:--"
        return timeOnlyFmt.format(Instant.ofEpochMilli(utcMs))
    }

    private data class StopRow(
        val label: String,
        val arrUtcMs: Long?,
        val arrNs: Long?,
        val depUtcMs: Long?,
        val depNs: Long?,
        val source: String
    )

    private fun renderJourneySummary(journeyId: String): String {
        val sb = StringBuilder("Journey: $journeyId\n\n")
        db.readableDatabase.rawQuery(
            "SELECT line_code, mode, status, start_utc_ms, start_elapsed_ns, end_elapsed_ns FROM journeys WHERE journey_id = ?",
            arrayOf(journeyId)
        ).use { c ->
            if (c.moveToFirst()) {
                val dur = if (!c.isNull(5)) DualTimestamp.durationSeconds(c.getLong(4), c.getLong(5)) else null
                val durStr = dur?.let {
                    val m = (it / 60).toInt()
                    val s = (it % 60).toInt()
                    "${m}m ${s}s (${"%.1f".format(Locale.US, it)}s)"
                } ?: "In progress / missing"
                sb.append("Line: ${c.getString(0)} | Mode: ${c.getString(1)} | Status: ${c.getString(2)}\n")
                sb.append("Start (SGT): ${DualTimestamp.formatSgt(c.getLong(3))}\n")
                sb.append("Duration: $durStr\n")
            }
        }

        // Compute Ride Roughness, Magnetic Traction Load, and Steps directly from SQLite
        var linMean = 0.0
        var linRms = 0.0
        db.readableDatabase.rawQuery(
            "SELECT COUNT(*), AVG(x*x + y*y + z*z), AVG(ABS(x) + ABS(y) + ABS(z)) FROM motion_observations WHERE journey_id = ? AND sensor_type = 'linear_acceleration'",
            arrayOf(journeyId)
        ).use { c ->
            if (c.moveToFirst() && c.getLong(0) > 0L) {
                val ms = c.getDouble(1)
                linRms = sqrt(ms.coerceAtLeast(0.0))
                linMean = c.getDouble(2) / 1.732
            }
        }
        val roughLabel = when {
            linRms < 0.25 -> "Smooth"
            linRms < 0.48 -> "Moderate"
            else -> "Rough"
        }

        var magAvgUt = 0.0
        var magPeakUt = 0.0
        db.readableDatabase.rawQuery(
            "SELECT COUNT(*), AVG(x*x + y*y + z*z), MAX(x*x + y*y + z*z) FROM motion_observations WHERE journey_id = ? AND sensor_type = 'magnetometer'",
            arrayOf(journeyId)
        ).use { c ->
            if (c.moveToFirst() && c.getLong(0) > 0L) {
                magAvgUt = sqrt(c.getDouble(1).coerceAtLeast(0.0))
                magPeakUt = sqrt(c.getDouble(2).coerceAtLeast(0.0))
            }
        }
        val magLabel = when {
            magPeakUt < 80.0 -> "Low"
            magPeakUt < 180.0 -> "Moderate"
            else -> "High Traction"
        }

        var stepCount = 0L
        db.readableDatabase.rawQuery(
            "SELECT COUNT(*) FROM motion_observations WHERE journey_id = ? AND sensor_type = 'step_detector'",
            arrayOf(journeyId)
        ).use { c ->
            if (c.moveToFirst()) stepCount = c.getLong(0)
        }

        sb.append("\n=== RIDE SUMMARY (FROM IMU) ===\n")
        sb.append(String.format(Locale.US, "• Ride Roughness: %.3f m/s² RMS (%s)\n", linRms, roughLabel))
        sb.append(String.format(Locale.US, "• Magnetic Load : avg %.0f µT | peak %.0f µT (%s)\n", magAvgUt, magPeakUt, magLabel))
        sb.append("• Steps Detected: $stepCount (walking / transfers)\n")

        // Collect events and build Per-Segment Run & Dwell Table
        val gpsStops = mutableListOf<StopRow>()
        val radioStops = mutableListOf<StopRow>()
        val imuStops = mutableListOf<StopRow>()
        val lineSwitches = mutableListOf<String>()
        val rawEvents = mutableListOf<String>()

        var openGpsStn: String? = null
        var openGpsArrU: Long? = null
        var openGpsArrNs: Long? = null
        var openImuIdx = 0
        var openImuArrU: Long? = null
        var openImuArrNs: Long? = null

        db.readableDatabase.rawQuery(
            "SELECT station_id, event_type, event_utc_ms, event_elapsed_ns, detection_method, confidence_level, supporting_evidence_json FROM detected_events WHERE journey_id = ? ORDER BY event_elapsed_ns ASC",
            arrayOf(journeyId)
        ).use { c ->
            while (c.moveToNext()) {
                val stn = c.getString(0) ?: "-"
                val evType = c.getString(1)
                val utcMs = c.getLong(2)
                val elNs = c.getLong(3)
                val method = c.getString(4)
                val conf = c.getString(5)
                val evJson = c.getString(6) ?: ""
                rawEvents.add("• $stn | $evType | ${fmtTime(utcMs)} | $method [$conf]")

                when (evType) {
                    "line_switch" -> lineSwitches.add("${fmtTime(utcMs)}: $evJson")
                    "radio_station_match", "manual_station_override" -> {
                        val tag = if (evType == "manual_station_override") "MAN" else "RAD"
                        radioStops.add(StopRow(stn, utcMs, elNs, null, null, tag))
                    }
                    "station_arrival" -> {
                        if (openGpsStn != null) {
                            gpsStops.add(StopRow(openGpsStn!!, openGpsArrU, openGpsArrNs, null, null, "GPS"))
                        }
                        openGpsStn = stn
                        openGpsArrU = utcMs
                        openGpsArrNs = elNs
                    }
                    "station_departure" -> {
                        if (openGpsStn == stn) {
                            gpsStops.add(StopRow(stn, openGpsArrU, openGpsArrNs, utcMs, elNs, "GPS"))
                            openGpsStn = null
                            openGpsArrU = null
                            openGpsArrNs = null
                        }
                    }
                    "imu_stop_arrival" -> {
                        openImuIdx++
                        openImuArrU = utcMs
                        openImuArrNs = elNs
                    }
                    "imu_stop_departure" -> {
                        if (openImuArrNs != null) {
                            imuStops.add(StopRow("IMU#$openImuIdx", openImuArrU, openImuArrNs, utcMs, elNs, "IMU"))
                            openImuArrU = null
                            openImuArrNs = null
                        }
                    }
                }
            }
        }
        if (openGpsStn != null) {
            gpsStops.add(StopRow(openGpsStn!!, openGpsArrU, openGpsArrNs, null, null, "GPS"))
        }

        if (lineSwitches.isNotEmpty()) {
            sb.append("• Line Switches : ${lineSwitches.size}\n")
            for (ls in lineSwitches) sb.append("    $ls\n")
        }

        fun appendStopTable(title: String, rows: List<StopRow>) {
            if (rows.isEmpty()) return
            sb.append("\n=== $title ===\n")
            sb.append("Stop   | Arrive   | Depart   | Dwell | Run\n")
            sb.append("-------+----------+----------+-------+------\n")
            var prevDepNs: Long? = null
            for (r in rows) {
                val dwellStr = if (r.arrNs != null && r.depNs != null) {
                    "${((r.depNs - r.arrNs) / 1_000_000_000L)}s"
                } else "-"
                val runStr = if (prevDepNs != null && r.arrNs != null && r.arrNs > prevDepNs) {
                    val rs = (r.arrNs - prevDepNs) / 1_000_000_000L
                    "${rs / 60}m${"%02d".format(rs % 60)}s"
                } else "-"
                sb.append(
                    String.format(
                        Locale.US,
                        "%-6s | %-8s | %-8s | %5s | %s\n",
                        r.label.take(6),
                        fmtTime(r.arrUtcMs),
                        fmtTime(r.depUtcMs),
                        dwellStr,
                        runStr
                    )
                )
                prevDepNs = r.depNs ?: r.arrNs
            }
        }

        appendStopTable("PER-SEGMENT RUN & DWELL (GPS)", gpsStops)
        appendStopTable("RADIO / MANUAL STATION MATCHES", radioStops)
        appendStopTable("PER-SEGMENT RUN & DWELL (IMU BACKUP)", imuStops)

        val locCount = countForJourney("location_observations", journeyId)
        val motCount = countForJourney("motion_observations", journeyId)
        val wifiCount = countForJourney("wifi_observations", journeyId)
        val cellCount = countForJourney("cell_observations", journeyId)
        val telCount = countForJourney("system_telemetry", journeyId)
        val manCount = countForJourney("manual_confirmations", journeyId)
        sb.append("\n=== RAW OBSERVATIONS ===\n")
        sb.append("• GPS fixes: $locCount | IMU: $motCount | Wi-Fi APs: $wifiCount | Cell: $cellCount\n")
        sb.append("• Telemetry: $telCount | Manual confirms: $manCount\n")

        sb.append("\n=== DETECTED EVENTS (${rawEvents.size}) ===\n")
        if (rawEvents.isEmpty()) {
            sb.append("(None yet.)\n")
        } else {
            for (line in rawEvents) sb.append("$line\n")
        }
        return sb.toString()
    }
}
