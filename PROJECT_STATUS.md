# Project Status (PROJECT_STATUS.md)

**Last Updated:** 2026-12-13  
**Repository:** `https://github.com/CoastCoder143/PMIS`

## Current Development Phase
PMIS **v0.12.0 (`versionCode=14`)** built, tested, and installed on Samsung `SM-A326B` (`RFCR712QJLH`): adds **multi-line HMM leg segmentation (`--line AUTO` default in `fuse_journey_hmm.py`)**, **cross-line rolling-baseline resets + ML phone-check hold**, and **lean 3-stream 50 Hz IMU persistence** (~40% smaller future recordings while PC hosts all historical data & analysis).

## Completed Work
- **PMIS v0.12.0 Multi-Line HMM Segmentation, Cross-Line Baseline Reset & Lean IMU (`2026-12-13`):**
  - Implemented `fuse_multiline_journey_hmm` (`hmm_multiline_v1.0.0`) to split journeys across `>= 60`-step transfer walks & `line_switch` events, infer each leg's MRT line, and reconstruct multi-line journeys end-to-end (`EWL ↔ CCL ↔ NEL`).
  - Added per-train rolling baseline resets (`resetTrainBaseline()` on `25+ s` transfer walks & `line_switch`) and `12 s` idle-motor gyro-handling hold across `ImuStopDetector.kt` and `imu_ml_classifier.py`.
  - Updated `MotionSensorCollector.kt` to log `linear_acceleration` + `gyroscope` + `magnetometer` + `step_detector` (~40% storage savings vs. logging redundant `accelerometer` + `gravity`).
- **PMIS v0.11.0 Multi-Line Interchange + Edge Snapping + Radio Map Backup (`2026-12-13`):**
  - Pulled `708,583,424`-byte SQLite (`integrity_check=ok`) containing `6` EWL/CCL/NEL journeys including `2026-12-13` outbound (`EW26 → EW21/CC22 → CC13/NE12 → NE18`, `60.7m`, `0` drops) & return (`NE15 → NE12/CC13 → CC22/EW21 → EW26`, `53.9m`, `0` drops).
  - Measured `0.0%` Platform A vs. B fixed BSSID overlap at `Buona Vista` & `Serangoon` and clean `270–318` step interchange walks (`132–165 s`), motivating automatic 2-line pedometer switching + Platform B re-anchoring.
  - Exported standalone `radio_map_backup_20261213.json` (`722` clean Wi-Fi APs, `94` Cell towers) and added JSON export/import + `deleteJourneysKeepRadioMap()` in Android; added braking/launch edge snapping across Kotlin & Python.
- **PMIS v0.10.0 3D Magnetic Traction Classifier + 6-Ride `imu_ml_gbdt_v1.1.0` (`2026-12-13`):**
  - Analyzed `2026-12-12` `EW26 → EW1` ride (`70.80 min`, `0` dropped samples, `2,958` fresh GPS fixes at `3.3 m` avg acc, `17/17` GPS stations incl. `EW2` L3 at `22.2 m`, `26/26` ML stops, `26` radio matches, `3` manual confirms, `457` clean APs across `25` EWL stations) plus `EW3 → EW1` **pocket test** (`328` GPS fixes down to `1.7 m`, `3/3` ML & radio matches).
  - Implemented 3D magnetometer variance (`magVecStdUt`) & 1 s total-field shift (`magDeltaUt`) in `ImuStopDetector.kt`, `MrtRecordingService.kt`, and `MrtRecordingActivity.kt`, and mirrored 18 causal features + per-ride equal weighting into `train_imu_stop_classifier.py` and `imu_ml_classifier.py` (`docs/IMU_ML_BENCHMARK.md`, `DECISIONS.md` ADR-016).
- **PMIS v0.9.0 On-Device ML + Viterbi HMM + Active Collection (`2026-12-12`):**
  - Trained & exported `imu_stop_gbdt_v1.json` (`17,288 bytes`, 40 trees, depth 3) on `3,591` GPS-labeled 1 s buckets across 5 real `SM-A326B` rides (mean LORO AUC `0.9153`, F1 `0.7451`; documented in `docs/IMU_ML_BENCHMARK.md`). Implemented pure Kotlin (`ImuStopMlModel.kt`, `ImuMlAssetRepository.kt`) and pure Python (`imu_ml_classifier.py`) evaluators.
  - Built `hmm_station_matcher.py` (`hmm_fusion_v1.0.0`) + `tools/export/fuse_journey_hmm.py` CLI (verified `100%` station sequence recovery on Dec 8 & Dec 10 rides, bridging `EW16`/`EW4` Wi-Fi gaps cleanly).
  - Added `ActiveCollectionAdvisor` showing `mapped/total` active line coverage and triggering scans/prompts only for `< 3 APs` stations.
- **PMIS v0.8.0 Field-Hardened Release & Offline EWL Wi-Fi Seeding (`2026-12-12`):**
  - Updated `build_mrt_database.py` to use LTA `RTS_LVL_NU == 3` elevated platform centroids for mixed interchanges (`EW2`, `EW8`, `EW21`, `CG1`, `NS9`), placing `EW2 Tampines` `33–61 m` from real train stops.
  - Upgraded to `radio_fp_v1.2.0` (`25 s`/`30 s` window, `125 m`/`140 m` gates, `120 s` cooldown, empty-confirm UI guard), `gps_passage_v1.5.0` (cold-start displacement fallback), and `imu_dwell_v2.3.0` (`12 s` quiet-mag hold), and seeded A32 offline `station_wifi_fingerprints` across verified Dec 8 + Dec 10 EWL stations.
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
