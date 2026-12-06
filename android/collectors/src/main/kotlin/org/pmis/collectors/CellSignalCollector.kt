package org.pmis.collectors

import android.annotation.SuppressLint
import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.telephony.CellIdentityGsm
import android.telephony.CellIdentityLte
import android.telephony.CellIdentityNr
import android.telephony.CellIdentityWcdma
import android.telephony.CellInfo
import android.telephony.CellInfoGsm
import android.telephony.CellInfoLte
import android.telephony.CellInfoNr
import android.telephony.CellInfoWcdma
import android.telephony.CellSignalStrengthGsm
import android.telephony.CellSignalStrengthLte
import android.telephony.CellSignalStrengthNr
import android.telephony.CellSignalStrengthWcdma
import android.telephony.SubscriptionManager
import android.telephony.TelephonyManager
import org.pmis.core.CellObservation

/**
 * Pure AOSP Cellular CellInfo collector (LTE / NR 5G / WCDMA / GSM; works with active OR expired
 * SIM cards in emergency/limited-camp mode; zero Google Play Services).
 */
class CellSignalCollector(
    private val context: Context,
    private val pollIntervalMs: Long = 5_000L,
    private val onCellBatch: (List<CellObservation>) -> Unit
) {
    private val telephonyManager = context.getSystemService(Context.TELEPHONY_SERVICE) as? TelephonyManager
    private val subscriptionManager = context.getSystemService(Context.TELEPHONY_SUBSCRIPTION_SERVICE) as? SubscriptionManager
    private val handler = Handler(Looper.getMainLooper())
    private var started = false

    @Volatile
    var pollCount: Int = 0
        private set

    @Volatile
    var totalObsCount: Long = 0L
        private set

    @Volatile
    var lastCellCount: Int = 0
        private set

    @Volatile
    var lastRadioType: String? = null
        private set

    @Volatile
    var lastServingPci: Int? = null
        private set

    @Volatile
    var lastServingCi: Long? = null
        private set

    @Volatile
    var lastServingRsrpDbm: Int? = null
        private set

    @Volatile
    var lastPlmn: String? = null
        private set

    @Volatile
    var lastStatusNote: String = "Idle"
        private set

    private val pollRunnable = object : Runnable {
        override fun run() {
            if (!started) return
            pollCells()
            handler.postDelayed(this, pollIntervalMs)
        }
    }

    fun start(): Boolean {
        if (started) return true
        if (telephonyManager == null) {
            lastStatusNote = "No telephony"
            return false
        }
        started = true
        pollCount = 0
        totalObsCount = 0L
        lastCellCount = 0
        lastRadioType = null
        lastServingPci = null
        lastServingCi = null
        lastServingRsrpDbm = null
        lastPlmn = null
        lastStatusNote = "Polling..."
        handler.post(pollRunnable)
        return true
    }

    fun stop() {
        if (!started) return
        started = false
        handler.removeCallbacks(pollRunnable)
    }

    @SuppressLint("MissingPermission")
    private fun resolveActiveTelephonyManager(): TelephonyManager? {
        val base = telephonyManager ?: return null
        try {
            val subs = subscriptionManager?.activeSubscriptionInfoList.orEmpty()
            if (subs.isNotEmpty()) {
                return base.createForSubscriptionId(subs.first().subscriptionId)
            }
        } catch (_: SecurityException) {
            // READ_PHONE_STATE may be denied; fall back to default TelephonyManager
        } catch (_: Exception) {
        }
        return base
    }

    @SuppressLint("MissingPermission")
    private fun pollCells() {
        val tm = resolveActiveTelephonyManager() ?: return
        try {
            tm.requestCellInfoUpdate(
                context.mainExecutor,
                object : TelephonyManager.CellInfoCallback() {
                    override fun onCellInfo(cellInfo: MutableList<CellInfo>) {
                        if (!started) return
                        if (cellInfo.isNotEmpty()) {
                            handleCellInfoList(cellInfo)
                        } else {
                            fallbackAllCellInfo(tm)
                        }
                    }

                    override fun onError(errorCode: Int, detail: Throwable?) {
                        if (!started) return
                        fallbackAllCellInfo(tm)
                    }
                }
            )
        } catch (_: SecurityException) {
            lastStatusNote = "Need Location perm"
        } catch (_: Exception) {
            fallbackAllCellInfo(tm)
        }
    }

    @SuppressLint("MissingPermission")
    private fun fallbackAllCellInfo(tm: TelephonyManager) {
        try {
            val list = tm.allCellInfo.orEmpty()
            handleCellInfoList(list)
        } catch (_: SecurityException) {
            lastStatusNote = "Need Location perm"
        } catch (_: Exception) {
            lastStatusNote = "Unavailable"
        }
    }

    private fun handleCellInfoList(cells: List<CellInfo>) {
        pollCount++
        val nowUtcMs = System.currentTimeMillis()
        val nowElapsedNs = SystemClock.elapsedRealtimeNanos()
        val obs = ArrayList<CellObservation>(cells.size)

        for (ci in cells) {
            val parsed = parseCellInfo(ci, nowUtcMs, nowElapsedNs)
            if (parsed != null) obs.add(parsed)
        }

        lastCellCount = obs.size
        if (obs.isEmpty()) {
            lastStatusNote = "0 towers (no SIM / no signal)"
            return
        }

        totalObsCount += obs.size
        val primary = obs.firstOrNull { it.isRegistered } ?: obs.first()
        lastRadioType = primary.radioType
        lastServingPci = primary.pci
        lastServingCi = primary.ci
        lastServingRsrpDbm = primary.rsrpDbm ?: primary.rssiDbm
        lastPlmn = if (!primary.mcc.isNullOrBlank() && !primary.mnc.isNullOrBlank()) {
            "${primary.mcc}-${primary.mnc}"
        } else {
            null
        }
        val pciStr = primary.pci?.let { "PCI=$it" } ?: "PCI=?"
        val rsrpStr = (primary.rsrpDbm ?: primary.rssiDbm)?.let { "${it} dBm" } ?: "? dBm"
        lastStatusNote = "${primary.radioType} ${lastPlmn ?: ""} $pciStr ($rsrpStr) [${obs.size} cell${if (obs.size == 1) "" else "s"}]"
        onCellBatch(obs)
    }

    private fun validInt(v: Int): Int? = if (v == CellInfo.UNAVAILABLE || v == Int.MAX_VALUE || v < -200) null else v
    private fun validNonNegInt(v: Int): Int? = if (v == CellInfo.UNAVAILABLE || v == Int.MAX_VALUE || v < 0) null else v
    private fun validLong(v: Long): Long? = if (v == CellInfo.UNAVAILABLE_LONG || v == Long.MAX_VALUE || v < 0L) null else v

    private fun parseCellInfo(info: CellInfo, utcMs: Long, elapsedNs: Long): CellObservation? {
        return when (info) {
            is CellInfoLte -> {
                val id: CellIdentityLte = info.cellIdentity
                val ss: CellSignalStrengthLte = info.cellSignalStrength
                CellObservation(
                    utcEpochMs = utcMs,
                    elapsedRealtimeNs = elapsedNs,
                    radioType = "LTE",
                    isRegistered = info.isRegistered,
                    mcc = id.mccString,
                    mnc = id.mncString,
                    ci = validNonNegInt(id.ci)?.toLong(),
                    pci = validNonNegInt(id.pci),
                    tac = validNonNegInt(id.tac),
                    earfcn = validNonNegInt(id.earfcn),
                    rsrpDbm = validInt(ss.rsrp),
                    rsrqDb = validInt(ss.rsrq),
                    rssnrDb = validInt(ss.rssnr),
                    rssiDbm = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) validInt(ss.rssi) else validInt(ss.dbm),
                    timingAdvance = validNonNegInt(ss.timingAdvance)
                )
            }
            is CellInfoNr -> {
                val id = info.cellIdentity as? CellIdentityNr ?: return null
                val ss = info.cellSignalStrength as? CellSignalStrengthNr ?: return null
                CellObservation(
                    utcEpochMs = utcMs,
                    elapsedRealtimeNs = elapsedNs,
                    radioType = "NR",
                    isRegistered = info.isRegistered,
                    mcc = id.mccString,
                    mnc = id.mncString,
                    ci = validLong(id.nci),
                    pci = validNonNegInt(id.pci),
                    tac = validNonNegInt(id.tac),
                    earfcn = validNonNegInt(id.nrarfcn),
                    rsrpDbm = validInt(ss.ssRsrp) ?: validInt(ss.csiRsrp),
                    rsrqDb = validInt(ss.ssRsrq) ?: validInt(ss.csiRsrq),
                    rssnrDb = validInt(ss.ssSinr) ?: validInt(ss.csiSinr),
                    rssiDbm = validInt(ss.dbm),
                    timingAdvance = null
                )
            }
            is CellInfoWcdma -> {
                val id: CellIdentityWcdma = info.cellIdentity
                val ss: CellSignalStrengthWcdma = info.cellSignalStrength
                CellObservation(
                    utcEpochMs = utcMs,
                    elapsedRealtimeNs = elapsedNs,
                    radioType = "WCDMA",
                    isRegistered = info.isRegistered,
                    mcc = id.mccString,
                    mnc = id.mncString,
                    ci = validNonNegInt(id.cid)?.toLong(),
                    pci = validNonNegInt(id.psc),
                    tac = validNonNegInt(id.lac),
                    earfcn = validNonNegInt(id.uarfcn),
                    rsrpDbm = validInt(ss.dbm),
                    rsrqDb = null,
                    rssnrDb = null,
                    rssiDbm = validInt(ss.dbm),
                    timingAdvance = null
                )
            }
            is CellInfoGsm -> {
                val id: CellIdentityGsm = info.cellIdentity
                val ss: CellSignalStrengthGsm = info.cellSignalStrength
                CellObservation(
                    utcEpochMs = utcMs,
                    elapsedRealtimeNs = elapsedNs,
                    radioType = "GSM",
                    isRegistered = info.isRegistered,
                    mcc = id.mccString,
                    mnc = id.mncString,
                    ci = validNonNegInt(id.cid)?.toLong(),
                    pci = validNonNegInt(id.bsic),
                    tac = validNonNegInt(id.lac),
                    earfcn = validNonNegInt(id.arfcn),
                    rsrpDbm = validInt(ss.dbm),
                    rsrqDb = null,
                    rssnrDb = null,
                    rssiDbm = validInt(ss.dbm),
                    timingAdvance = validNonNegInt(ss.timingAdvance)
                )
            }
            else -> null
        }
    }
}
