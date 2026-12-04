package org.pmis.app

import android.content.Context
import android.content.pm.PackageManager
import android.hardware.Sensor
import android.hardware.SensorManager
import android.os.Build
import android.os.Bundle
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity

class HardwareDiagnosticsActivity : AppCompatActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_hardware_diagnostics)

        val sm = getSystemService(Context.SENSOR_SERVICE) as SensorManager
        val sensors = sm.getSensorList(Sensor.TYPE_ALL)
        val hasBaro = sm.getDefaultSensor(Sensor.TYPE_PRESSURE) != null
        val pm = packageManager
        val hasGps = pm.hasSystemFeature(PackageManager.FEATURE_LOCATION_GPS)

        val sb = StringBuilder()
        sb.append("Device: ${Build.MANUFACTURER} ${Build.MODEL} (${Build.DEVICE})\n")
        sb.append("Android: ${Build.VERSION.RELEASE} (SDK ${Build.VERSION.SDK_INT})\n")
        sb.append("ABIs: ${Build.SUPPORTED_ABIS.joinToString(", ")}\n")
        sb.append("GPS Feature: $hasGps | Barometer Present: $hasBaro\n")
        sb.append("Total Exposed Sensors: ${sensors.size}\n\n")
        for (s in sensors) {
            val maxHz = if (s.minDelay > 0) "%.1f Hz".format(1_000_000.0 / s.minDelay) else "on-change"
            sb.append("• ${s.name} [${s.vendor}] | type=${s.type} | max=$maxHz | ${s.power} mA\n")
        }
        findViewById<TextView>(R.id.tvDiagnostics).text = sb.toString()
    }
}
