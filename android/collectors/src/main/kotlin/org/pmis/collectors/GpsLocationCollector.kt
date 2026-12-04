package org.pmis.collectors

import android.annotation.SuppressLint
import android.content.Context
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Build
import android.os.Bundle
import android.os.Looper
import android.os.SystemClock
import org.pmis.core.LocationSample

/**
 * Pure AOSP LocationManager collector (zero Google Play Services dependencies).
 */
class GpsLocationCollector(
    context: Context,
    private val minTimeMs: Long = 1000L,
    private val minDistanceM: Float = 0f,
    private val maxFreshAgeS: Double = 5.0,
    private val onSample: (LocationSample) -> Unit
) : LocationListener {

    private val locationManager = context.getSystemService(Context.LOCATION_SERVICE) as LocationManager
    private var started = false

    @SuppressLint("MissingPermission")
    fun start(): Boolean {
        if (started) return true
        if (!locationManager.isProviderEnabled(LocationManager.GPS_PROVIDER)) {
            return false
        }
        locationManager.requestLocationUpdates(
            LocationManager.GPS_PROVIDER,
            minTimeMs,
            minDistanceM,
            this,
            Looper.getMainLooper()
        )
        started = true
        return true
    }

    fun stop() {
        if (!started) return
        locationManager.removeUpdates(this)
        started = false
    }

    override fun onLocationChanged(location: Location) {
        val nowElapsedNs = SystemClock.elapsedRealtimeNanos()
        val nowUtcMs = System.currentTimeMillis()
        val fixElapsedNs = location.elapsedRealtimeNanos
        val ageS = ((nowElapsedNs - fixElapsedNs).coerceAtLeast(0L)) / 1_000_000_000.0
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
            provider = location.provider ?: LocationManager.GPS_PROVIDER,
            isFresh = ageS <= maxFreshAgeS,
            isGnssAvailable = true
        )
        onSample(sample)
    }

    @Deprecated("Deprecated in Java")
    override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) {}
    override fun onProviderEnabled(provider: String) {}
    override fun onProviderDisabled(provider: String) {}
}
