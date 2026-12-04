# System Architecture (`ARCHITECTURE.md`)

## 1. Architectural Layers & Separation of Concerns

PMIS separates hardware collection, local persistence, deterministic signal/geospatial processing, application-specific modules, and external analytics so no module is coupled to a single AI model, sensor app, or cloud backend:

```text
+-------------------------------------------------------------------+
|                      Application Modules                          |
|  [MRT Travel Time Intelligence (Active)]                          |
|  [Cycling | Telecom | Cross-Border | Env | Field Survey (Future)] |
+-------------------------------------------------------------------+
                                 |
+-------------------------------------------------------------------+
|                       Intelligence Layer                          |
|  - gps_passage_v1.0.0 (CPA interpolation + topology + hysteresis) |
|  - motion_fsm_v0.1.0  (orientation-independent IMU FSM, exp.)     |
|  - Monotonic journey metrics & descriptive statistics             |
|  - Optional future HMM/ML & local LLM (Phase 12 / Phase 20)       |
+-------------------------------------------------------------------+
                                 |
+-------------------------------------------------------------------+
|                      Data Management Layer                        |
|  - SQLite WAL database (21 tables, foreign keys ON, schema_ver)   |
|  - Immutable raw observations + versioned reprocessing            |
|  - Manual confirmation audit trail                                |
|  - Exporters: CSV, JSON, GeoJSON, GPX, SQLite, GeoPackage (QGIS)  |
+-------------------------------------------------------------------+
                                 |
+-------------------------------------------------------------------+
|                      Data Collection Layer                        |
|  - Native Android: LocationManager + SensorManager FGS (zero GMS) |
|  - FOSS Day-1 Bridge: phyphox CSV/ZIP & GPX importers             |
+-------------------------------------------------------------------+
                                 |
+-------------------------------------------------------------------+
|                     Device Hardware Layer                         |
|  - GNSS (L1+L5), 3-axis Accel/Gyro/Mag, System Telemetry, BLE/USB |
+-------------------------------------------------------------------+
```

## 2. Architecture Trade-Off Evaluation (Task 5)

| Option | Strengths | Weaknesses | Verdict |
|---|---|---|---|
| **Native Android (Kotlin, Pure AOSP)** | Reliable `FOREGROUND_SERVICE_LOCATION`, `PARTIAL_WAKE_LOCK`, SensorManager hardware batching, one-handed UI, zero GMS | Requires JDK/Android SDK to compile APK | **Selected for Mobile Collector** |
| **Termux + Termux:API** | Rapid CLI/Python iteration directly on phone | IPC overhead for 50 Hz IMU, OxygenOS background kills, no native Android FGS UI | **Selected for On-Device Audit & Supplementary CLI Only** |
| **PRoot-Distro (Linux)** | Standard Linux userland | Syscall overhead, no direct Android Sensor/Location FGS control | **Rejected for Primary Recording** |
| **FOSS Existing Recorders (`phyphox`, `GPSTest`)** | Zero build step, immediate physical testing | Lacks MRT line UI, real-time station matching, and PMIS SQLite schema | **Adopted as Day-1 Data Bridge via Importers** |

## 3. Timestamp Integrity Design

Every observation records:
1. `utc_epoch_ms` — UTC milliseconds since Unix epoch (formatted to `Asia/Singapore` UTC+08:00 for display).
2. `elapsed_realtime_ns` — Android monotonic `SystemClock.elapsedRealtimeNanos()` (advances continuously during deep sleep, immune to NTP/timezone jumps).

All segment durations, dwell times, CPA passage interpolations, and sensor sampling rates are computed exclusively from `elapsed_realtime_ns` differences.
