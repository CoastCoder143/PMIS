# Project Status (PROJECT_STATUS.md)

**Last Updated:** 2026-12-09  
**Repository:** `https://github.com/CoastCoder143/PMIS`

## Current Development Phase
PMIS **v0.7.0** built, tested, and installed on Samsung `SM-A326B` (`RFCR712QJLH`): incorporates field learnings from the full `2026-12-08` evening-peak **Jurong East (`EW24`) → Pasir Ris (`EW1`)** ride (`63.16 min`, `162 MB` SQLite, `0` dropped samples) — upgrading detectors to **`gps_passage_v1.4.0`** (`125 m` platform radius + `3`-fix canopy-multipath departure guard) and **`imu_dwell_v2.2.0`** (gyro phone-handling dwell hold + magnetometer braking/departure surge gate). Also independently verified **`111 / 111` unique `Wireless@SGx` BSSIDs** (`0` cross-station overlap, `0` randomized MACs) and `25` unique cellular towers (`13` matched offline OpenCelliD `MCC 525`).

## Completed Work
- **Repository & Governance:** Initialized Git repo (`main`), Apache-2.0 `LICENSE`, `AGENTS.md`, `DECISIONS.md` (ADR-001 through ADR-010), `ROADMAP.md`, `KNOWN_ISSUES.md` (KI-001 through KI-009), `CHANGELOG.md`, `.gitignore`.
- **Portable Android Toolchain:** Installed Temurin JDK `17.0.21.1+2`, Android SDK `platforms;android-35` + `build-tools;35.0.0` + `platform-tools` (`adb`), and Gradle `8.10.2` under `%USERPROFILE%\Android\toolchain\`.
- **PMIS v0.7.0 Field-Calibrated Detector Upgrade & `EW24 → EW1` Analysis (`2026-12-09`):**
  - Pulled & backed up `2026-12-07`/`2026-12-08` SQLite (`data/field_recordings/sm_a326b_ew24_ew1_20261209/`, gitignored), including full `63.16 min` `EW24 → EW1` ride (`1,632` GPS, `189,473` 50 Hz IMU/stream, `498` Wi-Fi, `1,276` Cell rows, `-8%` battery, `0` drops) and exported fused 24-station timetable (`ew24_to_ew1_timings_20261208.csv`, `60m 34s` in-train).
  - Verified `Wireless@SGx` per-station uniqueness (`111 / 111` unique enterprise BSSIDs with `0` overlap across `21 / 24` EWL stations + `0` overlap with `EW26–EW24`) and expired-SIM emergency LTE camping across all 4 Singapore telcos including underground `EW17–EW11`.
  - Upgraded to `gps_passage_v1.4.0` (`125 m` proximity catching `EW2` at `116 m`; `3`-fix departure guard blocking `EW3` canopy multipath blips) and `imu_dwell_v2.2.0` (gyro handling hold + magnetometer braking/departure surge gates).
- **PMIS v0.6.0 Offline Singapore Cell-DB & AOSP Network Fallback:**
  - Bundled `40,117` Singapore (`MCC 525`) cell towers (`2026-10-06` OpenCelliD, CC BY-SA 4.0) as a `645 KB` gzip asset (`sg_cell_towers_mcc525.csv.gz`) with `OfflineCellTowerLookup` showing instant offline nearest-MRT approximation even before ride #1.
  - Added pure-AOSP `LocationManager.NETWORK_PROVIDER` fallback (`gps_passage_v1.3.0`, active only when GPS is absent `>= 6 s`, accuracy `<= 85 m`, `gps_available=0` provenance) — works over mobile data or Wi-Fi hotspot from another phone and auto-anchors `RadioStationFingerprinter` on sharp (`<= 65 m`) station matches.
- **PMIS v0.5.0 GPS-Free Radio & IMU Upgrade (Android + Python):**
  - **Passive Wi-Fi BSSID Scanner (`WifiScanCollector`):** Scans nearby APs every `12 s` (works with Wi-Fi OFF via `wifi_scan_always_enabled`; `wifi_scan_throttle_enabled = 0` applied on `SM-A326B`), stores raw rows in `wifi_observations` and exports `*_wifi.csv`.
  - **Cellular Tower Logger (`CellSignalCollector`):** Polls `TelephonyManager.requestCellInfoUpdate` every `5 s` (fallback `allCellInfo`), stores LTE/NR/WCDMA/GSM `CI`, `PCI`, `TAC`, `EARFCN`, `RSRP`, `RSRQ`, `TA` in `cell_observations` and exports `*_cell.csv` — verified live on `SM-A326B` with expired SIM (`MCC 525-10`, LTE Band 8).
  - **Self-Learning Station Fingerprinter (`radio_fp_v1.0.0`):** Automatically learns stationary Wi-Fi APs & Cell towers at GPS-anchored, boarding, or manually confirmed stations; auto-flags moving commuter hotspots seen across ≥ 2 stations; matches stations offline without GPS and triggers automatic interchange `line_switch`.
  - **Walking-Filtered `imu_dwell_v2.1.0`:** Excludes `WALKING / TRANSFER` seconds (`step_detector` or `meanMag >= 1.15 m/s²`) from the 240 s adaptive baseline in both Kotlin and Python.
  - **SQLite `v2.0.0` Safe Migration & UX:** Non-destructive `onUpgrade(1 -> 2)` preserving existing recordings; track-sequence station picker across all `145` operational MRT stations + 1-tap `Confirm Next: <Station>` button + live Wi-Fi/Cellular/Radio Map status lines.
- **PMIS v0.4.0 Feature Upgrade (Android + Python):**
  - **Raw Satellite Status (`GnssStatus.Callback`):** Live used/visible satellites & `CN0 dB-Hz` readout (`tunnel / no sky` vs `locking` vs `OK`) + telemetry logging.
  - **Hardware Step Detector (`TYPE_STEP_DETECTOR`):** Ultra-low-power walking/transfer detection (`ACTIVITY_RECOGNITION`), integrated into `ImuStopDetector` to classify `WALKING / TRANSFER` and prevent false train stops while walking.
  - **Live & Post-Ride Human-Readable Summaries:** Live `Motion State`, `Ride Roughness` RMS, `Magnetic Traction Load (µT)`, and `Steps` on `MrtRecordingActivity`; journey picker + IMU summary + monospace **Per-Segment Run & Dwell Table** (GPS & IMU backup) on `JourneyReviewActivity`.
  - **Multi-Line Auto-Detect & Manual Override (`gps_passage_v1.2.0`):** Default `AUTO (Multi-Line)` recording, automatic interchange `line_switch` detection in both Kotlin & Python, and live `onManualStationOverride()` when tapping **I'm At Selected Station (Confirm / Switch)**.
- **Multi-Ride Field Trials Analysis (`SM-A326B`, `2026-12-03` & `2026-12-05`):**
  - Pulled & backed up `5` v0.2.0 field trials (`data/field_recordings/sm_a326b_trials_20261206/`, gitignored): AM EWL (`EW26 → EW19 → Tunnel`, 28.3 min), TEL Tunnel (`TE4 → TE8`, 10.1 min, manual mark `TE5 @ 18:38:41`), 2 short boarding checks, and Night EWL (`EW10 → EW26`, 41.3 min, `618,484` IMU rows, `63% → 60%` battery).
  - Diagnosed `0` GPS fixes on night EWL & screen-off GPS gaps on AM EWL: **Power Saving Mode (`low_power = 1`)** forced `GPS_DISABLED_WHEN_SCREEN_OFF`, overriding both `ACCESS_BACKGROUND_LOCATION` and `deviceidle whitelist` (plus Airplane Mode cold start). Disabled Power Saving on `SM-A326B` (`location power save mode` → `NO_CHANGE`).
  - Diagnosed fixed-threshold IMU merging on smooth seated rides (`cruising 0.21–0.25 m/s²` below v1.0.0 `0.26 m/s²` exit) and calibrated **`imu_dwell_v2.0.0`** across all 4 real MRT rides (`5/5` Dec 3 EWL, `12/12` Dec 5 AM EWL, `16/16` Dec 5 Night EWL zero-GPS stops `EW11..EW26`, `4/5` TEL tunnel).
- **PMIS v0.3.0 Android & Python Upgrade:**
  - Added `PowerManager.isPowerSaveMode` detection + Battery Saver settings shortcut to `MrtRecordingActivity` screen-off GPS banner.
  - Upgraded Kotlin `ImuStopDetector.kt` and Python `motion_analyzer.py` (`detect_imu_dwells`) to **`imu_dwell_v2.0.0`** (causal 240 s trailing `p15`–`p75` adaptive hysteresis) + unit tests in Kotlin & Python.
  - `gps_passage_v1.1.0` stale-fix guard & `missing_station` parity verified in field (zero bogus post-gap departures on `2026-12-05` AM EWL).
- **Device Cleanup & Mobile Linux (`SM-A326B`):**
  - Reclaimed **~30.4 GiB**, installed GitHub-signed **Termux (`v0.118.3`)** + **Termux:API (`v0.53.0`)**.
- **Official Singapore MRT Reference Database & Python Core:** Built & validated `150` canonical MRT stations (`145` operational) and `336` directional edges (`0` errors).

## Pending / Physical Verification Needed
- **Stage C GPS-Free Radio Fingerprint Ride (`v0.5.0` on `SM-A326B`):** Record a real EWL/TEL ride with the expired SIM inserted + Wi-Fi scanning enabled, tap `Confirm Next` once per stop on ride #1 to seed the offline Wi-Fi/Cell station map, then verify zero-touch automatic station matching on ride #2 with `0` GPS satellites.
- **Post-Dec 26, 2026 MRT Update:** Once TEL5 (`TE30 Bedok South`, `TE31/DT37 Sungei Bedok`) and DTL3e (`DT36 Xilin`) open on `2026-12-26`, re-import the updated LTA shapefile.
- **OnePlus Nord 4 (`CPH2663`)** USB ADB hardware audit & APK installation.
- First-time Termux package installation (`pkg update && pkg upgrade && pkg install python git sqlite openssh termux-api`).

## Required User Actions
1. **Before riding:** Leave the expired SIM card inserted (Airplane Mode OFF so LTE radio camps passively), keep Power Saving OFF, and select your boarding station (or tap `Confirm Next` as stops arrive on your first pass to train the offline Wi-Fi + Cell radio map).
2. All `145` currently completed operational Singapore MRT stations (EWL, NSL, NEL incl. `NE18`, CCL incl. `CCL6`, DTL incl. `DT4`, TEL incl. `TEL4`) are bundled offline inside the app.

## Immediate Next Steps
1. Test `v0.5.0` on a live MRT ride to collect real station Wi-Fi BSSID + LTE CellInfo fingerprints.
2. Build Phase 12 offline HMM/DP sequence matcher fusing `imu_dwell_v2.1.0` + `radio_fp_v1.0.0` across multi-ride logs.
