package org.pmis.app

import android.os.Bundle
import android.widget.Button
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import org.pmis.core.DualTimestamp
import org.pmis.storage.JourneyExporter
import org.pmis.storage.PmisDatabaseHelper

class JourneyReviewActivity : AppCompatActivity() {
    private lateinit var db: PmisDatabaseHelper
    private var selectedJourneyId: String? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_journey_review)
        db = PmisDatabaseHelper(this)

        val tvDetails = findViewById<TextView>(R.id.tvJourneyDetails)
        val ids = db.listJourneyIds()
        if (ids.isEmpty()) {
            tvDetails.text = "No recorded journeys yet."
        } else {
            selectedJourneyId = ids.first()
            tvDetails.text = renderJourneySummary(selectedJourneyId!!)
        }

        findViewById<Button>(R.id.btnExportJourney).setOnClickListener {
            val jid = selectedJourneyId ?: return@setOnClickListener
            val exported = JourneyExporter.exportJourney(this, db, jid)
            Toast.makeText(
                this,
                "Exported ${exported.size} files to ${exported.firstOrNull()?.parent}",
                Toast.LENGTH_LONG
            ).show()
        }

        findViewById<Button>(R.id.btnDeleteJourney).setOnClickListener {
            val jid = selectedJourneyId ?: return@setOnClickListener
            db.deleteJourney(jid)
            selectedJourneyId = db.listJourneyIds().firstOrNull()
            tvDetails.text = selectedJourneyId?.let { renderJourneySummary(it) } ?: "Journey deleted."
        }
    }

    private fun countForJourney(table: String, journeyId: String): Long {
        db.readableDatabase.rawQuery("SELECT COUNT(*) FROM $table WHERE journey_id = ?", arrayOf(journeyId)).use { c ->
            return if (c.moveToFirst()) c.getLong(0) else 0L
        }
    }

    private fun renderJourneySummary(journeyId: String): String {
        val sb = StringBuilder("Journey: $journeyId\n\n")
        db.readableDatabase.rawQuery(
            "SELECT line_code, mode, status, start_utc_ms, start_elapsed_ns, end_elapsed_ns FROM journeys WHERE journey_id = ?",
            arrayOf(journeyId)
        ).use { c ->
            if (c.moveToFirst()) {
                val dur = if (!c.isNull(5)) DualTimestamp.durationSeconds(c.getLong(4), c.getLong(5)) else null
                sb.append("Line: ${c.getString(0)} | Mode: ${c.getString(1)} | Status: ${c.getString(2)}\n")
                sb.append("Start (SGT): ${DualTimestamp.formatSgt(c.getLong(3))}\n")
                sb.append("Duration: ${dur?.let { "%.1f s".format(it) } ?: "In progress / missing"}\n")
            }
        }

        val locCount = countForJourney("location_observations", journeyId)
        val motCount = countForJourney("motion_observations", journeyId)
        val telCount = countForJourney("system_telemetry", journeyId)
        val manCount = countForJourney("manual_confirmations", journeyId)
        sb.append("\nRaw Observations Stored:\n")
        sb.append("• GPS fixes: $locCount\n")
        sb.append("• Motion IMU samples: $motCount\n")
        sb.append("• System telemetry rows: $telCount\n")
        sb.append("• Manual confirmations: $manCount\n\n")

        sb.append("Detected Station Events:\n")
        var evCount = 0
        db.readableDatabase.rawQuery(
            "SELECT station_id, event_type, event_utc_ms, detection_method, confidence_level FROM detected_events WHERE journey_id = ? ORDER BY event_elapsed_ns ASC",
            arrayOf(journeyId)
        ).use { c ->
            while (c.moveToNext()) {
                evCount++
                val stn = c.getString(0) ?: "-"
                val sgt = DualTimestamp.formatSgt(c.getLong(2))
                sb.append("• $stn | ${c.getString(1)} | $sgt | ${c.getString(3)} [${c.getString(4)}]\n")
            }
        }
        if (evCount == 0) {
            sb.append("(None yet — station events trigger on outdoor/viaduct MRT rides.)\n")
        }
        return sb.toString()
    }
}
