package org.pmis.core

import kotlin.math.*

/**
 * Pure-Kotlin geospatial math (Haversine distance and local tangent-plane CPA interpolation).
 */
object GeoMath {
    private const val EARTH_RADIUS_M = 6_371_008.8

    fun haversineMeters(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
        val phi1 = Math.toRadians(lat1)
        val phi2 = Math.toRadians(lat2)
        val dPhi = Math.toRadians(lat2 - lat1)
        val dLam = Math.toRadians(lon2 - lon1)
        val a = sin(dPhi / 2.0).pow(2) + cos(phi1) * cos(phi2) * sin(dLam / 2.0).pow(2)
        return 2.0 * EARTH_RADIUS_M * asin(min(1.0, sqrt(a)))
    }

    /**
     * Closest Point of Approach along segment (lat1, lon1) -> (lat2, lon2) relative to (stnLat, stnLon).
     * Returns Pair(fraction in [0.0, 1.0], closestDistanceMeters).
     */
    fun cpaPassageFraction(
        lat1: Double,
        lon1: Double,
        lat2: Double,
        lon2: Double,
        stnLat: Double,
        stnLon: Double
    ): Pair<Double, Double> {
        val cosLat = cos(Math.toRadians(stnLat))
        val mPerDegLat = 111_132.92
        val mPerDegLon = 111_412.84 * cosLat
        val x1 = (lon1 - stnLon) * mPerDegLon
        val y1 = (lat1 - stnLat) * mPerDegLat
        val x2 = (lon2 - stnLon) * mPerDegLon
        val y2 = (lat2 - stnLat) * mPerDegLat
        val dx = x2 - x1
        val dy = y2 - y1
        val denom = dx * dx + dy * dy
        if (denom < 1e-6) {
            return 0.5 to hypot(x1, y1)
        }
        val t = (-(x1 * dx + y1 * dy) / denom).coerceIn(0.0, 1.0)
        val cx = x1 + t * dx
        val cy = y1 + t * dy
        return t to hypot(cx, cy)
    }
}
