package org.pmis.app

import android.Manifest
import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import org.pmis.collectors.MrtRecordingService
import org.pmis.storage.MrtAssetRepository

class MrtRecordingActivity : AppCompatActivity() {

    private lateinit var spinnerLine: Spinner
    private lateinit var spinnerDirection: Spinner
    private lateinit var spinnerBoarding: Spinner
    private lateinit var cbCalibration: CheckBox
    private lateinit var btnStart: Button
    private lateinit var btnStop: Button
    private lateinit var btnScreenOffSetup: Button
    private lateinit var tvScreenOffHealth: TextView
    private lateinit var tvStatus: TextView
    private var stationIds: List<String> = emptyList()

    private val permLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { grants ->
        val fineOk = grants[Manifest.permission.ACCESS_FINE_LOCATION] == true
        if (!fineOk) {
            Toast.makeText(this, "Fine location permission is required for MRT GPS recording.", Toast.LENGTH_LONG).show()
        }
        refreshScreenOffHealth()
    }

    private val bgLocationLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (!granted) {
            Toast.makeText(
                this,
                "For reliable screen-off GPS, set Location to 'Allow all the time' in App Settings.",
                Toast.LENGTH_LONG
            ).show()
        }
        refreshScreenOffHealth()
    }

    private val statusReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            renderStatusIntent(intent)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_mrt_recording)

        spinnerLine = findViewById(R.id.spinnerLine)
        spinnerDirection = findViewById(R.id.spinnerDirection)
        spinnerBoarding = findViewById(R.id.spinnerBoarding)
        cbCalibration = findViewById(R.id.cbCalibration)
        btnStart = findViewById(R.id.btnStartRecording)
        btnStop = findViewById(R.id.btnStopRecording)
        btnScreenOffSetup = findViewById(R.id.btnScreenOffSetup)
        tvScreenOffHealth = findViewById(R.id.tvScreenOffHealth)
        tvStatus = findViewById(R.id.tvRecordingStatus)

        val net = MrtAssetRepository.loadNetwork(this)
        val lines = listOf("AUTO (Multi-Line)") + net.lines.keys.sorted()
        spinnerLine.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, lines)
        spinnerDirection.adapter = ArrayAdapter(
            this,
            android.R.layout.simple_spinner_dropdown_item,
            listOf("Auto-detect", "forward", "reverse")
        )

        val operational = net.stations.values
            .filter { it.operationalStatus == "operational" }
            .sortedBy { it.stationId }
        stationIds = listOf("") + operational.map { it.stationId }
        val stationLabels = listOf("(Optional: Pick Station to Start / Confirm)") + operational.map { "${it.stationCodes} — ${it.stationName}" }
        spinnerBoarding.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, stationLabels)

        btnStart.setOnClickListener {
            if (!hasRequiredPermissions()) {
                requestPermissions()
                return@setOnClickListener
            }
            val rawLine = spinnerLine.selectedItem.toString()
            val line = if (rawLine.startsWith("AUTO")) "AUTO" else rawLine
            val dirSel = spinnerDirection.selectedItem.toString()
            val dir = if (dirSel == "Auto-detect") null else dirSel
            val boardIdx = spinnerBoarding.selectedItemPosition
            val boardId = if (boardIdx > 0) stationIds[boardIdx] else null
            val mode = if (cbCalibration.isChecked) "calibration" else "automatic"

            val svc = Intent(this, MrtRecordingService::class.java).apply {
                action = MrtRecordingService.ACTION_START
                putExtra(MrtRecordingService.EXTRA_LINE_CODE, line)
                putExtra(MrtRecordingService.EXTRA_DIRECTION, dir)
                putExtra(MrtRecordingService.EXTRA_BOARDING_ID, boardId)
                putExtra(MrtRecordingService.EXTRA_MODE, mode)
            }
            ContextCompat.startForegroundService(this, svc)
        }

        btnStop.setOnClickListener {
            startService(Intent(this, MrtRecordingService::class.java).apply {
                action = MrtRecordingService.ACTION_STOP
            })
        }

        findViewById<Button>(R.id.btnManualConfirm).setOnClickListener {
            val boardIdx = spinnerBoarding.selectedItemPosition
            val stnId = if (boardIdx > 0) stationIds[boardIdx] else null
            val label = if (boardIdx > 0) stationLabels[boardIdx] else "Unlabelled mark"
            startService(Intent(this, MrtRecordingService::class.java).apply {
                action = MrtRecordingService.ACTION_MANUAL_CONFIRM
                putExtra(MrtRecordingService.EXTRA_STATION_ID, stnId)
            })
            Toast.makeText(this, "Confirmed station: $label", Toast.LENGTH_SHORT).show()
        }

        btnScreenOffSetup.setOnClickListener {
            guideScreenOffSetup()
        }
    }

    override fun onStart() {
        super.onStart()
        refreshScreenOffHealth()
        val filter = IntentFilter(MrtRecordingService.ACTION_STATUS_BROADCAST)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(statusReceiver, filter, RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("DEPRECATION")
            registerReceiver(statusReceiver, filter)
        }
        if (MrtRecordingService.isRecording) {
            btnStart.isEnabled = false
            btnStop.isEnabled = true
            startService(Intent(this, MrtRecordingService::class.java).apply {
                action = MrtRecordingService.ACTION_REQUEST_STATUS
            })
        } else {
            btnStart.isEnabled = true
            btnStop.isEnabled = false
            tvStatus.text = "Status: IDLE\nSelect line and press Start Recording."
        }
    }

    override fun onStop() {
        unregisterReceiver(statusReceiver)
        super.onStop()
    }

    private fun renderStatusIntent(intent: Intent) {
        val rec = intent.getBooleanExtra("is_recording", false)
        btnStart.isEnabled = !rec
        btnStop.isEnabled = rec
        if (!rec) {
            tvStatus.text = "Status: IDLE\nRecording stopped and saved locally."
            return
        }
        val elapsed = intent.getLongExtra("elapsed_s", 0L)
        val mins = elapsed / 60L
        val secs = elapsed % 60L
        val activeLine = intent.getStringExtra("active_line") ?: "AUTO"
        val latest = intent.getStringExtra("latest_station") ?: "-"
        val next = intent.getStringExtra("next_station") ?: "-"
        val gpsOk = intent.getBooleanExtra("gps_available", false)
        val gpsFixes = intent.getIntExtra("gps_fix_count", 0)
        val satsUsed = intent.getIntExtra("gnss_sats_used", 0)
        val satsVis = intent.getIntExtra("gnss_sats_visible", 0)
        val avgCn0 = intent.getDoubleExtra("gnss_avg_cn0", 0.0)
        val samples = intent.getLongExtra("sample_count", 0L)
        val accelHz = intent.getDoubleExtra("accel_hz", 0.0)
        val steps = intent.getLongExtra("step_count", 0L)
        val stnEvents = intent.getIntExtra("recorded_stations", 0)
        val imuStops = intent.getIntExtra("imu_stops", 0)
        val motionState = intent.getStringExtra("motion_state") ?: "INITIALIZING"
        val roughRms = intent.getDoubleExtra("roughness_rms", 0.0)
        val roughLabel = intent.getStringExtra("roughness_label") ?: "Smooth"
        val magUt = intent.getDoubleExtra("mag_ut", 0.0)
        val magStd = intent.getDoubleExtra("mag_std_ut", 0.0)
        val magLabel = intent.getStringExtra("mag_traction_label") ?: "Idle"
        val bat = if (intent.hasExtra("battery_pct")) "${intent.getFloatExtra("battery_pct", 0f).toInt()}%" else "--"

        val satDiag = when {
            satsVis == 0 -> "0/0 sats (tunnel / no sky)"
            satsUsed == 0 -> "0/$satsVis sats (locking, ${"%.1f".format(avgCn0)} dB-Hz)"
            else -> "$satsUsed/$satsVis sats (${"%.1f".format(avgCn0)} dB-Hz)"
        }

        val gpsLine = if (intent.hasExtra("last_lat") && intent.hasExtra("last_lon")) {
            val lat = intent.getDoubleExtra("last_lat", 0.0)
            val lon = intent.getDoubleExtra("last_lon", 0.0)
            val acc = if (intent.hasExtra("last_accuracy_m")) "±${"%.1f".format(intent.getDoubleExtra("last_accuracy_m", 0.0))} m" else ""
            val spd = if (intent.hasExtra("last_speed_mps")) "${"%.1f".format(intent.getDoubleExtra("last_speed_mps", 0.0))} m/s" else ""
            "GPS: ${if (gpsOk) "OK" else "Stale"} — $satDiag ($gpsFixes fixes)\n  ${"%.5f".format(lat)}, ${"%.5f".format(lon)} ($acc $spd)"
        } else {
            "GPS: $satDiag ($gpsFixes fixes)"
        }

        tvStatus.text = buildString {
            appendLine("Status: RECORDING ● | Active Line: $activeLine")
            appendLine("Elapsed: ${"%02d:%02d".format(mins, secs)} (${elapsed}s) | Battery: $bat")
            appendLine(gpsLine)
            appendLine("Motion: $motionState | Steps: $steps")
            appendLine("Roughness: ${"%.3f".format(roughRms)} m/s² ($roughLabel)")
            appendLine("Magnetics: ${"%.0f".format(magUt)} µT (σ=${"%.1f".format(magStd)} — $magLabel)")
            appendLine("IMU: $samples samples (~${"%.1f".format(accelHz)} Hz accel)")
            appendLine("Latest station: $latest | Next: $next")
            append("GPS station events: $stnEvents | IMU stops: $imuStops")
        }
    }

    private fun hasBackgroundLocation(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.ACCESS_BACKGROUND_LOCATION
            ) == PackageManager.PERMISSION_GRANTED
        } else {
            true
        }
    }

    private fun isIgnoringBatteryOptimizations(): Boolean {
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        return pm.isIgnoringBatteryOptimizations(packageName)
    }

    private fun isPowerSaveMode(): Boolean {
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        return pm.isPowerSaveMode
    }

    private fun refreshScreenOffHealth() {
        val bgOk = hasBackgroundLocation()
        val batOk = isIgnoringBatteryOptimizations()
        val powerSaveOff = !isPowerSaveMode()
        tvScreenOffHealth.text = when {
            bgOk && batOk && powerSaveOff -> "Screen-off GPS: READY (All-the-time location + Unrestricted battery + Power Saving OFF)"
            else -> {
                val missing = buildList {
                    if (!powerSaveOff) add("Turn OFF Power Saving Mode (disables screen-off GPS!)")
                    if (!bgOk) add("Background Location (Allow all the time)")
                    if (!batOk) add("Unrestricted Battery")
                }.joinToString(" + ")
                "Screen-off GPS WARNING — $missing"
            }
        }
    }

    @SuppressLint("BatteryLife")
    private fun guideScreenOffSetup() {
        if (!hasRequiredPermissions()) {
            requestPermissions()
            return
        }
        if (isPowerSaveMode()) {
            Toast.makeText(
                this,
                "Power Saving Mode disables GPS when the screen is off. Please turn Power Saving OFF.",
                Toast.LENGTH_LONG
            ).show()
            startActivity(Intent(Settings.ACTION_BATTERY_SAVER_SETTINGS))
            return
        }
        if (!hasBackgroundLocation() && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            bgLocationLauncher.launch(Manifest.permission.ACCESS_BACKGROUND_LOCATION)
            return
        }
        if (!isIgnoringBatteryOptimizations()) {
            val intent = Intent(
                Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                Uri.parse("package:$packageName")
            )
            startActivity(intent)
            return
        }
        Toast.makeText(this, "Screen-off GPS, Unrestricted Battery & Power Saving OFF are all ready.", Toast.LENGTH_SHORT).show()
    }

    private fun hasRequiredPermissions(): Boolean {
        val fine = ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
        val notif = if (Build.VERSION.SDK_INT >= 33) {
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
        } else true
        return fine && notif
    }

    private fun requestPermissions() {
        val perms = mutableListOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            perms.add(Manifest.permission.ACTIVITY_RECOGNITION)
        }
        if (Build.VERSION.SDK_INT >= 33) {
            perms.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        permLauncher.launch(perms.toTypedArray())
    }
}
