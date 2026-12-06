package org.pmis.collectors

import android.annotation.SuppressLint
import android.content.Context
import android.location.GnssStatus
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import org.pmis.core.LocationSample

data class GnssStatusSnapshot(
    val satellitesVisible: Int = 0,
    val satellitesUsed: Int = 0,
    val avgCn0DbHz: Double = 0.0
)

/**
 * Pure AOSP LocationManager (GPS_PROVIDER + optional NETWORK_PROVIDER fallback) + GnssStatus
 * collector (zero Google Play Services SDK dependencies).
 */
class GpsLocationCollector(
    private val context: Context,
    private val minTimeMs: Long = 1000L,
    private val minDistanceM: Float = 0f,
    private val maxFreshAgeS: Double = 5.0,
    private val enableNetworkFallback: Boolean = true,
    private val networkMinTimeMs: Long = 3000L,
    private val onGnssStatus: ((GnssStatusSnapshot) -> Unit)? = null,
    private val onSample: (LocationSample) -> Unit
) : LocationListener {

    private val locationManager = context.getSystemService(Context.LOCATION_SERVICE) as LocationManager
    private val mainHandler = Handler(Looper.getMainLooper())
    private var started = false

    @Volatile
    var lastGnssStatus: GnssStatusSnapshot = GnssStatusSnapshot()
        private set

    private val gnssCallback = object : GnssStatus.Callback() {
        override fun onSatelliteStatusChanged(status: GnssStatus) {
            val total = status.satelliteCount
            var used = 0
            var usedCn0Sum = 0.0
            val visibleCn0 = ArrayList<Double>(total)
            for (i in 0 until total) {
                val cn0 = status.getCn0DbHz(i).toDouble()
                if (cn0 > 0.0) visibleCn0.add(cn0)
                if (status.usedInFix(i)) {
                    used++
                    if (cn0 > 0.0) usedCn0Sum += cn0
                }
            }
            val avgCn0 = when {
                used > 0 && usedCn0Sum > 0.0 -> usedCn0Sum / used
                visibleCn0.isNotEmpty() -> {
                    visibleCn0.sortDescending()
                    val top = visibleCn0.take(4)
                    top.sum() / top.size
                }
                else -> 0.0
            }
            val snap = GnssStatusSnapshot(
                satellitesVisible = total,
                satellitesUsed = used,
                avgCn0DbHz = avgCn0
            )
            lastGnssStatus = snap
            onGnssStatus?.invoke(snap)
        }

        override fun onStopped() {
            val snap = GnssStatusSnapshot(0, 0, 0.0)
            lastGnssStatus = snap
            onGnssStatus?.invoke(snap)
        }
    }

    @SuppressLint("MissingPermission")
    fun start(): Boolean {
        if (started) return true
        val gpsEnabled = locationManager.isProviderEnabled(LocationManager.GPS_PROVIDER)
        val netEnabled = enableNetworkFallback && locationManager.isProviderEnabled(LocationManager.NETWORK_PROVIDER)
        if (!gpsEnabled && !netEnabled) {
            return false
        }
        if (gpsEnabled) {
            locationManager.requestLocationUpdates(
                LocationManager.GPS_PROVIDER,
                minTimeMs,
                minDistanceM,
                this,
                Looper.getMainLooper()
            )
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    locationManager.registerGnssStatusCallback(context.mainExecutor, gnssCallback)
                } else {
                    @Suppress("DEPRECATION")
                    locationManager.registerGnssStatusCallback(gnssCallback, mainHandler)
                }
            } catch (_: SecurityException) {
                // Gracefully continue with LocationListener even if GNSS status is unavailable
            }
        }
        if (netEnabled) {
            try {
                locationManager.requestLocationUpdates(
                    LocationManager.NETWORK_PROVIDER,
                    networkMinTimeMs,
                    minDistanceM,
                    this,
                    Looper.getMainLooper()
                )
            } catch (_: Exception) {
                // Optional fallback; ignore if OEM disables network provider
            }
        }
        started = true
        return true
    }

    fun stop() {
        if (!started) return
        locationManager.removeUpdates(this)
        try {
            locationManager.unregisterGnssStatusCallback(gnssCallback)
        } catch (_: Exception) {
        }
        lastGnssStatus = GnssStatusSnapshot()
        started = false
    }

    override fun onLocationChanged(location: Location) {
        val nowElapsedNs = SystemClock.elapsedRealtimeNanos()
        val nowUtcMs = System.currentTimeMillis()
        val fixElapsedNs = location.elapsedRealtimeNanos
        val ageS = ((nowElapsedNs - fixElapsedNs).coerceAtLeast(0L)) / 1_000_000_000.0
        val prov = location.provider ?: LocationManager.GPS_PROVIDER
        val isGps = prov == LocationManager.GPS_PROVIDER
        val sample = LocationSample(
            utcEpochMs = nowUtcMs,
            elapsedRealtimeNs = nowElapsedNs,
            fixElapsedNs = fixElapsedNs,
            fixAgeS = ageS,
            latitude = location.latitude,
            longitude = location.longitude,
            altitudeM = if (location.hasAltitude()) location.altitude else null,
            accuracyM = if (location.hasAccuracy()) location.accuracy.toDouble() else null,
            verticalAccuracyM = if (location.hasVerticalAccuracy()) location.verticalAccuracyMeters.toDouble() else null,
            speedMps = if (location.hasSpeed()) location.speed.toDouble() else null,
            speedAccuracyMps = if (location.hasSpeedAccuracy()) location.speedAccuracyMetersPerSecond.toDouble() else null,
            bearingDeg = if (location.hasBearing()) location.bearing.toDouble() else null,
            bearingAccuracyDeg = if (Build.VERSION.SDK_INT >= 26 && location.hasBearingAccuracy()) location.bearingAccuracyDegrees.toDouble() else null,
            provider = prov,
            isFresh = ageS <= maxFreshAgeS,
            isGnssAvailable = isGps
        )
        onSample(sample)
    }

    @Deprecated("Deprecated in Java")
    override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) {}
    override fun onProviderEnabled(provider: String) {}
    override fun onProviderDisabled(provider: String) {}
}
