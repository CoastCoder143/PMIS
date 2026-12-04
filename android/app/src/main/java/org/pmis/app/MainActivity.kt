package org.pmis.app

import android.content.Intent
import android.os.Bundle
import android.widget.Button
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import org.pmis.storage.PmisDatabaseHelper

class MainActivity : AppCompatActivity() {
    private lateinit var db: PmisDatabaseHelper

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        db = PmisDatabaseHelper(this)
        db.recoverInterruptedJourneys()

        findViewById<Button>(R.id.btnMrtMode).setOnClickListener {
            startActivity(Intent(this, MrtRecordingActivity::class.java))
        }
        findViewById<Button>(R.id.btnJourneyHistory).setOnClickListener {
            startActivity(Intent(this, JourneyReviewActivity::class.java))
        }
        findViewById<Button>(R.id.btnHardwareDiagnostics).setOnClickListener {
            startActivity(Intent(this, HardwareDiagnosticsActivity::class.java))
        }
        findViewById<Button>(R.id.btnDataManagement).setOnClickListener {
            showDataManagementDialog()
        }

        val futureIds = listOf(
            R.id.btnCyclingFuture to "Cycling Mode — planned for Phase 19",
            R.id.btnTransportFuture to "Transport Mode — planned for Phase 19",
            R.id.btnNetworkFuture to "Network Survey Mode — planned for Phase 19",
            R.id.btnFieldFuture to "Field Survey Mode — planned for Phase 19"
        )
        for ((id, msg) in futureIds) {
            findViewById<Button>(id).setOnClickListener {
                Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun showDataManagementDialog() {
        val count = db.listJourneyIds().size
        AlertDialog.Builder(this)
            .setTitle("Data Management ($count journeys)")
            .setMessage("All PMIS data is stored locally in SQLite WAL mode. You can erase all local journeys here.")
            .setPositiveButton("Close", null)
            .setNeutralButton("Delete All Local Data") { _, _ ->
                db.deleteAllData()
                Toast.makeText(this, "All local PMIS journeys deleted.", Toast.LENGTH_SHORT).show()
            }
            .show()
    }
}
