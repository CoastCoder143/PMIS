# Android & OxygenOS Platform Capabilities (`ANDROID_CAPABILITIES.md`)

> [!IMPORTANT]
> Platform behaviors marked `[Officially Documented]` apply to AOSP Android 14/15 (API 34/35). Behavior specific to OnePlus OxygenOS 14/15 must be verified physically on the target device (`[Unverified — Physical Audit Required]`).

## 1. Operating System & Virtualization

| Capability | Status / Specification | Evidence Class | Verification Command / Method |
|---|---|---|---|
| Android Version | OxygenOS 14.1 (Android 14, API 34) / upgradable to Android 15 (API 35) | `[Manufacturer Claim]` / `[Unverified]` | `adb shell getprop ro.build.version.release` & `ro.build.version.sdk` |
| Linux Kernel Version | Expected Linux 6.1 GKI on Snapdragon 7+ Gen 3 | `[Unverified — Physical Audit Required]` | `adb shell uname -a` |
| Android Virtualization Framework (AVF) & pKVM | Expected hardware support on ARMv9 / Android 14+ GKI, but OEM firmware (`ro.boot.hypervisor.*`, `android.software.virtualization_framework`) may restrict non-privileged VM creation | `[Officially Documented]` / `[Unverified]` | `adb shell pm list features \| findstr virtual`; `getprop ro.boot.hypervisor.vm.supported` |
| Native Linux VM / Terminal | Android 15 QPR2+ introduced experimental Linux Terminal app on supported Pixel/AVF devices; availability on OxygenOS 15 is unconfirmed | `[Unverified — Physical Audit Required]` | Check Developer Options / `com.android.virtualization.terminal` |
| Termux + PRoot-Distro | Compatible on unrooted Android 14/15 when installed from **GitHub Releases or F-Droid** (Play Store build is deprecated/frozen). Subject to Android 12+ Phantom Process Killer (`max_phantom_processes=32`) for heavy child processes unless adjusted via ADB (`device_config put activity_manager max_phantom_processes 2147483647`) or Developer Options ("Disable child process restrictions") | `[Officially Documented]` | Install Termux from F-Droid/GitHub; run `termux_device_audit.sh` |

## 2. Foreground Services, Sensors & Background Execution

1. **Foreground Service Types (Android 14+, API 34+):** `[Officially Documented]`
   - PMIS targets `targetSdk = 35` and declares `android:foregroundServiceType="location"` on `MrtRecordingService`.
   - Requires `FOREGROUND_SERVICE` and `FOREGROUND_SERVICE_LOCATION` permissions plus runtime grant of `ACCESS_FINE_LOCATION` **before** calling `Service.startForeground(..., FOREGROUND_SERVICE_TYPE_LOCATION)`.
   - Starting recording only from a visible `Activity` satisfies Android 14/15 "while-in-use" FGS start eligibility without requiring `ACCESS_BACKGROUND_LOCATION`.
2. **High-Sampling-Rate Sensors (`HIGH_SAMPLING_RATE_SENSORS`):** `[Officially Documented]`
   - Android 12+ limits sensor sampling rates to <= 200 Hz unless `HIGH_SAMPLING_RATE_SENSORS` is declared.
   - PMIS targets 25–50 Hz (`20,000–40,000 us` period) for accelerometer and gyroscope, well below 200 Hz, so `HIGH_SAMPLING_RATE_SENSORS` is intentionally omitted in MVP to preserve least-privilege compliance.
3. **Pure AOSP Location Without Google Play Services:** `[Officially Documented]`
   - PMIS uses `android.location.LocationManager.requestLocationUpdates(LocationManager.GPS_PROVIDER, 1000L, 0f, ...)` instead of `com.google.android.gms.location.FusedLocationProviderClient`.
   - Zero proprietary GMS dependencies; GNSS fixes carry monotonic `location.elapsedRealtimeNanos` for accurate age gating (`age_s = (nowElapsedNs - location.elapsedRealtimeNanos) / 1e9`).
4. **Wi-Fi & Cellular Scanning Restrictions:** `[Officially Documented]`
   - Android 9+ throttles foreground `WifiManager.startScan()` to **4 scans per 2 minutes** (and 1 per 30 min in background). Users can disable "Wi-Fi scan throttling" in Developer Options for research, or PMIS can passively read cached scan results without making Wi-Fi scanning mandatory for MRT detection.
   - `TelephonyManager.getAllCellInfo()` requires `ACCESS_FINE_LOCATION` and may be rate-limited by modem/OS (~1–10 s).

## 3. OnePlus OxygenOS 14 / 15 Battery Management Countermeasures

OxygenOS (ColorOS codebase) aggressively kills background services and revokes CPU wake locks shortly after screen-off (`[Community Documented — dontkillmyapp.com]`). Required physical device mitigations (documented in [FIELD_TESTING.md](FIELD_TESTING.md)):

1. **App Battery Management:** `Settings -> Apps -> App management -> PMIS -> Battery usage` -> Enable **Allow background activity** (and **Allow foreground activity** / **Allow auto launch** if shown); disable *Pause app activity if unused*.
2. **Battery Optimization Exemption:** `Settings -> Battery -> More settings -> Optimise battery use -> PMIS -> Don't optimise`.
3. **Lock in Recent Apps:** Open Recent Apps switcher -> tap menu (`⋮` / two dots) on PMIS card -> **Lock** (prevents system swipe-kill and reduces OxygenOS auto-revert of battery exemptions).
4. **In-App Protections:** `MrtRecordingService` holds a persistent high-priority foreground notification and `PowerManager.PARTIAL_WAKE_LOCK` (with explicit release on Stop/Destroy), logging service termination and lifecycle events to `system_telemetry`.

## 4. Compatibility & Limitations Register

| Area | Constraint / Risk | Impact on PMIS | Mitigation |
|---|---|---|---|
| OxygenOS Screen-Off Throttling | Aggressive ColorOS task killer may suspend CPU or sensor delivery | Dropped samples or gaps during pocketed MRT rides | FGS `location` + `PARTIAL_WAKE_LOCK` + OxygenOS settings + dropped-sample telemetry |
| No Barometer (Nord 4) | Cannot measure tunnel pressure pulses or floor/depth pressure changes | Excludes barometric algorithms (e.g., M-Loc) | Use GNSS + 3-axis IMU + network topology; verify barometer absence physically |
| USB 2.0 Type-C | 480 Mbps USB 2.0; likely no DisplayPort Alt Mode | No desktop monitor via USB-C; external USB serial/DAQ works fine | Use Windows/QGIS or SSH/ADB for desktop visualization |
| Scoped Storage (Android 11+) | Direct `/sdcard/` arbitrary writes restricted | Cannot write anywhere arbitrarily without SAF | Store SQLite in app-private storage (`getDatabasePath`), export via `FileProvider` / SAF (`ACTION_CREATE_DOCUMENT`) |
| ADB / USB Debugging | Disabled by default | Required for `adb_device_audit.py` and sideloading debug APKs | Enable Developer Options -> USB Debugging (and "Disable permission monitoring" on ColorOS/OxygenOS if ADB grants fail) |
