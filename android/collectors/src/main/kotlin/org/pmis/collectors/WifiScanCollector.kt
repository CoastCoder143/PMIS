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
import java.util.ArrayDeque
import java.util.Locale

/**
 * Pure AOSP passive Wi-Fi BSSID/RSSI collector (works even with Wi-Fi OFF when
 * "Wi-Fi scanning always available" is enabled; zero Google Play Services).
 */
class WifiScanCollector(
    private val context: Context,
    private val throttledScanIntervalMs: Long = 31_000L,
    private val unthrottledScanIntervalMs: Long = 12_000L,
    private val onScanBatch: (List<WifiObservation>) -> Unit
) {
    companion object {
        private const val THROTTLE_WINDOW_MS = 122_000L
        private const val THROTTLE_MAX_SCANS = 4
        private const val OPPORTUNISTIC_MIN_GAP_THROTTLED_MS = 15_000L
        private const val OPPORTUNISTIC_MIN_GAP_UNTHROTTLED_MS = 5_000L
    }

    private val wifiManager = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
    private val handler = Handler(Looper.getMainLooper())
    private var started = false
    private var lastMaxScanTsUs: Long = -1L
    private val recentActiveScanElapsedMs = ArrayDeque<Long>()
    private var lastActiveScanElapsedMs: Long = 0L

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

    val isScanThrottleEnabled: Boolean
        get() = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            try {
                wifiManager?.isScanThrottleEnabled != false
            } catch (_: Exception) {
                true
            }
        } else {
            true
        }

    private fun effectiveIntervalMs(): Long =
        if (isScanThrottleEnabled) throttledScanIntervalMs else unthrottledScanIntervalMs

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
            triggerScan(isOpportunistic = false)
            handler.postDelayed(this, effectiveIntervalMs())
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
        recentActiveScanElapsedMs.clear()
        lastActiveScanElapsedMs = 0L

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

    /**
     * Triggers an out-of-cycle scan on high-value events (IMU stop or confirmed station dwell)
     * while respecting Android's 4-scans-per-2-minutes budget when scan throttling is active.
     */
    fun triggerOpportunisticScan() {
        handler.post {
            if (!started) return@post
            if (triggerScan(isOpportunistic = true)) {
                handler.removeCallbacks(periodicTrigger)
                handler.postDelayed(periodicTrigger, effectiveIntervalMs())
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun triggerScan(isOpportunistic: Boolean): Boolean {
        val nowMs = SystemClock.elapsedRealtime()
        while (recentActiveScanElapsedMs.isNotEmpty() &&
            (nowMs - recentActiveScanElapsedMs.first()) > THROTTLE_WINDOW_MS
        ) {
            recentActiveScanElapsedMs.removeFirst()
        }
        val throttled = isScanThrottleEnabled
        if (isOpportunistic) {
            val minGap = if (throttled) OPPORTUNISTIC_MIN_GAP_THROTTLED_MS else OPPORTUNISTIC_MIN_GAP_UNTHROTTLED_MS
            if (lastActiveScanElapsedMs > 0L && (nowMs - lastActiveScanElapsedMs) < minGap) {
                return false
            }
        }
        if (throttled && recentActiveScanElapsedMs.size >= THROTTLE_MAX_SCANS) {
            // Budget full; read latest OS cached results instead of tripping OS throttle penalty
            ingestLatestScanResults(forceEmit = false)
            return false
        }
        return try {
            val ok = wifiManager?.startScan() ?: false
            recentActiveScanElapsedMs.addLast(nowMs)
            lastActiveScanElapsedMs = nowMs
            if (!ok) {
                ingestLatestScanResults(forceEmit = false)
            }
            true
        } catch (_: SecurityException) {
            false
        } catch (_: Exception) {
            false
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
        val cleaned = raw.replace("\u0000", "").trim().removePrefix("\"").removeSuffix("\"")
        return if (cleaned.isEmpty() || cleaned == "<unknown ssid>") null else cleaned
    }
}
