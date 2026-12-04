package org.pmis.collectors

import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.StatFs

data class TelemetrySnapshot(
    val batteryPct: Float?,
    val tempC: Float?,
    val availMemMb: Float,
    val availStorageMb: Float
)

object SystemTelemetryCollector {
    fun capture(context: Context): TelemetrySnapshot {
        val intent = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val level = intent?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val scale = intent?.getIntExtra(BatteryManager.EXTRA_SCALE, -1) ?: -1
        val pct = if (level >= 0 && scale > 0) (level * 100f / scale) else null
        val tempDeci = intent?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, Int.MIN_VALUE) ?: Int.MIN_VALUE
        val tempC = if (tempDeci != Int.MIN_VALUE) tempDeci / 10f else null

        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val mi = ActivityManager.MemoryInfo()
        am.getMemoryInfo(mi)
        val availMemMb = mi.availMem / (1024f * 1024f)

        val stat = StatFs(context.filesDir.absolutePath)
        val availStorageMb = stat.availableBytes / (1024f * 1024f)

        return TelemetrySnapshot(pct, tempC, availMemMb, availStorageMb)
    }
}
