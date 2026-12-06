package org.pmis.collectors

import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.wifi.ScanResult
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import org.pmis.core.WifiObservation
import java.util.Locale

/**
 * Pure AOSP passive Wi-Fi BSSID/RSSI collector (works even with Wi-Fi OFF when
 * "Wi-Fi scanning always available" is enabled; zero Google Play Services).
 */
class WifiScanCollector(
    private val context: Context,
    private val scanIntervalMs: Long = 12_000L,
    private val onScanBatch: (List<WifiObservation>) -> Unit
) {
    private val wifiManager = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
    private val handler = Handler(Looper.getMainLooper())
    private var started = false
    private var lastMaxScanTsUs: Long = -1L

    @Volatile
    var scanCount: Int = 0
        private set

    @Volatile
    var totalObsCount: Long = 0L
        private set

    @Volatile
    var lastApCount: Int = 0
        private set

    @Volatile
    var lastStrongestSsid: String? = null
        private set

    @Volatile
    var lastStrongestRssiDbm: Int? = null
        private set

    val isScanningAlwaysAvailable: Boolean
        get() = try {
            @Suppress("DEPRECATION")
            wifiManager?.isScanAlwaysAvailable == true || wifiManager?.isWifiEnabled == true
        } catch (_: Exception) {
            false
        }

    private val scanReceiver = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context, intent: Intent) {
            if (intent.action == WifiManager.SCAN_RESULTS_AVAILABLE_ACTION) {
                ingestLatestScanResults(forceEmit = false)
            }
        }
    }

    private val periodicTrigger = object : Runnable {
        override fun run() {
            if (!started) return
            triggerScan()
            handler.postDelayed(this, scanIntervalMs)
        }
    }

    fun start(): Boolean {
        if (started) return true
        val wm = wifiManager ?: return false
        started = true
        scanCount = 0
        totalObsCount = 0L
        lastApCount = 0
        lastStrongestSsid = null
        lastStrongestRssiDbm = null
        lastMaxScanTsUs = -1L

        val filter = IntentFilter(WifiManager.SCAN_RESULTS_AVAILABLE_ACTION)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            context.registerReceiver(scanReceiver, filter, Context.RECEIVER_EXPORTED)
        } else {
            @Suppress("DEPRECATION")
            context.registerReceiver(scanReceiver, filter)
        }

        // Capture any recent cached results immediately, then kick off periodic active scans
        ingestLatestScanResults(forceEmit = true)
        handler.post(periodicTrigger)
        return wm.isWifiEnabled || isScanningAlwaysAvailable
    }

    fun stop() {
        if (!started) return
        started = false
        handler.removeCallbacks(periodicTrigger)
        try {
            context.unregisterReceiver(scanReceiver)
        } catch (_: Exception) {
        }
    }

    @Suppress("DEPRECATION")
    private fun triggerScan() {
        try {
            val ok = wifiManager?.startScan() ?: false
            if (!ok) {
                // If OS throttled startScan(), still read latest cached results if fresh
                ingestLatestScanResults(forceEmit = false)
            }
        } catch (_: SecurityException) {
        } catch (_: Exception) {
        }
    }

    @SuppressLint("MissingPermission")
    private fun ingestLatestScanResults(forceEmit: Boolean) {
        val wm = wifiManager ?: return
        val results: List<ScanResult> = try {
            wm.scanResults.orEmpty()
        } catch (_: SecurityException) {
            return
        } catch (_: Exception) {
            return
        }
        if (results.isEmpty()) return

        val maxTsUs = results.maxOfOrNull { it.timestamp } ?: 0L
        if (!forceEmit && maxTsUs > 0L && maxTsUs == lastMaxScanTsUs) {
            // Identical OS scan batch already recorded; skip duplicate writes
            return
        }
        if (maxTsUs > 0L) {
            lastMaxScanTsUs = maxTsUs
        }

        val nowUtcMs = System.currentTimeMillis()
        val nowElapsedNs = SystemClock.elapsedRealtimeNanos()
        val obs = ArrayList<WifiObservation>(results.size)

        var strongestSsid: String? = null
        var strongestRssi = Int.MIN_VALUE

        for (sr in results) {
            val bssid = sr.BSSID?.trim()?.lowercase(Locale.US) ?: continue
            if (bssid.isEmpty() || bssid == "00:00:00:00:00:00" || bssid == "02:00:00:00:00:00") continue
            val ssid = extractSsid(sr)
            val obsElapsedNs = if (sr.timestamp > 0L) sr.timestamp * 1000L else nowElapsedNs
            val deltaMs = (obsElapsedNs - nowElapsedNs) / 1_000_000L
            val obsUtcMs = nowUtcMs + deltaMs
            val widthMhz = when (sr.channelWidth) {
                ScanResult.CHANNEL_WIDTH_20MHZ -> 20
                ScanResult.CHANNEL_WIDTH_40MHZ -> 40
                ScanResult.CHANNEL_WIDTH_80MHZ -> 80
                ScanResult.CHANNEL_WIDTH_160MHZ -> 160
                ScanResult.CHANNEL_WIDTH_80MHZ_PLUS_MHZ -> 160
                else -> null
            }
            obs.add(
                WifiObservation(
                    utcEpochMs = obsUtcMs,
                    elapsedRealtimeNs = obsElapsedNs,
                    bssid = bssid,
                    ssid = ssid,
                    rssiDbm = sr.level,
                    frequencyMhz = sr.frequency,
                    channelWidthMhz = widthMhz
                )
            )
            if (sr.level > strongestRssi) {
                strongestRssi = sr.level
                strongestSsid = ssid?.takeIf { it.isNotBlank() } ?: bssid
            }
        }

        if (obs.isNotEmpty()) {
            scanCount++
            totalObsCount += obs.size
            lastApCount = obs.size
            lastStrongestSsid = strongestSsid
            lastStrongestRssiDbm = if (strongestRssi != Int.MIN_VALUE) strongestRssi else null
            onScanBatch(obs)
        }
    }

    private fun extractSsid(sr: ScanResult): String? {
        val raw = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            sr.wifiSsid?.toString()
        } else {
            @Suppress("DEPRECATION")
            sr.SSID
        } ?: return null
        val cleaned = raw.trim().removePrefix("\"").removeSuffix("\"")
        return if (cleaned.isEmpty() || cleaned == "<unknown ssid>") null else cleaned
    }
}
