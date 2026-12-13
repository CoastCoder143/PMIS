package org.pmis.app

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.widget.Button
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import org.pmis.storage.JourneyExporter
import org.pmis.storage.PmisDatabaseHelper

class MainActivity : AppCompatActivity() {
    private lateinit var db: PmisDatabaseHelper

    private val importRadioMapLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri == null) return@registerForActivityResult
        runCatching {
            val json = contentResolver.openInputStream(uri)?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }
                ?: error("Cannot open selected file")
            db.importRadioMapJson(json)
        }.onSuccess { (wifiN, cellN) ->
            Toast.makeText(
                this,
                "Imported $wifiN Wi-Fi APs & $cellN Cell towers into Radio Map.",
                Toast.LENGTH_LONG
            ).show()
        }.onFailure { err ->
            Toast.makeText(this, "Radio Map import failed: ${err.message}", Toast.LENGTH_LONG).show()
        }
    }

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
        val wifiCount = db.countCleanWifiFingerprints()
        val cellCount = db.countCellFingerprints()
        val options = arrayOf(
            "Export Radio Map Backup (JSON)",
            "Import Radio Map Backup (JSON)",
            "Clear Recorded Journeys (Keep Radio Map)",
            "Delete EVERYTHING (Incl. Radio Map)"
        )
        AlertDialog.Builder(this)
            .setTitle("Data: $count journeys | $wifiCount Wi-Fi APs | $cellCount Cells")
            .setItems(options) { _, which ->
                when (which) {
                    0 -> {
                        val res = JourneyExporter.exportRadioMapBackup(this, db)
                        val loc = if (res.publicSavedCount > 0) res.publicDirLabel else res.internalFiles.first().parent
                        Toast.makeText(
                            this,
                            "Backed up $wifiCount Wi-Fi APs & $cellCount Cells to $loc",
                            Toast.LENGTH_LONG
                        ).show()
                    }
                    1 -> importRadioMapLauncher.launch(arrayOf("application/json", "*/*"))
                    2 -> AlertDialog.Builder(this)
                        .setTitle("Clear Old Journeys?")
                        .setMessage("Deletes $count recorded journeys & compacts SQLite, while keeping all $wifiCount Wi-Fi APs and $cellCount Cell towers.")
                        .setPositiveButton("Clear Journeys") { _, _ ->
                            val deleted = db.deleteJourneysKeepRadioMap()
                            Toast.makeText(
                                this,
                                "Cleared $deleted journeys; kept $wifiCount Wi-Fi APs & $cellCount Cells.",
                                Toast.LENGTH_LONG
                            ).show()
                        }
                        .setNegativeButton("Cancel", null)
                        .show()
                    3 -> AlertDialog.Builder(this)
                        .setTitle("Delete ALL Local Data?")
                        .setMessage("This erases all journeys AND your learned Wi-Fi/Cell Radio Map.")
                        .setPositiveButton("Delete All") { _, _ ->
                            db.deleteAllData()
                            Toast.makeText(this, "All local PMIS data deleted.", Toast.LENGTH_SHORT).show()
                        }
                        .setNegativeButton("Cancel", null)
                        .show()
                }
            }
            .setNegativeButton("Close", null)
            .show()
    }
}
