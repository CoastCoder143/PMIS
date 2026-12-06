# Project Status (PROJECT_STATUS.md)

**Last Updated:** 2026-12-06  
**Repository:** `https://github.com/CoastCoder143/PMIS`

## Current Development Phase
Multi-ride Stage A & Stage B field trials on Samsung `SM-A326B` (`2026-12-05`, 5 trials / `177 MB` / `1.22M` 50 Hz IMU samples, `0` drops) analyzed `[Independently Verified]`; Power Saving Mode disabled (`GPS_DISABLED_WHEN_SCREEN_OFF` → `NO_CHANGE`); `org.pmis.app` upgraded to **v0.4.0** (`GnssStatus` satellite diagnostics, hardware `TYPE_STEP_DETECTOR`, live & post-ride IMU summaries with Per-Segment Run & Dwell Table, and `gps_passage_v1.2.0` `AUTO` multi-line switching + manual station override).

## Completed Work
- **Repository & Governance:** Initialized Git repo (`main`), Apache-2.0 `LICENSE`, `AGENTS.md`, `DECISIONS.md` (ADR-001 through ADR-010), `ROADMAP.md`, `KNOWN_ISSUES.md` (KI-001 through KI-009), `CHANGELOG.md`, `.gitignore`.
- **Portable Android Toolchain:** Installed Temurin JDK `17.0.21.1+2`, Android SDK `platforms;android-35` + `build-tools;35.0.0` + `platform-tools` (`adb`), and Gradle `8.10.2` under `%USERPROFILE%\Android\toolchain\`.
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
- **Stage A Verification Ride (v0.3.0 with Power Saving OFF):** Confirm continuous 1 Hz screen-off GPS on an above-ground EWL ride + live `imu_dwell_v2.0.0` stop separation.
- **Phase 12 Underground Station Sequence Matcher (HMM/DP):** Use the backed-up `Dec 5` TEL tunnel & 41-min Night EWL recordings to map `imu_dwell_v2.0.0` stops onto exact underground station IDs automatically.
- **OnePlus Nord 4 (`CPH2663`)** USB ADB hardware audit & APK installation.
- First-time Termux package installation (`pkg update && pkg upgrade && pkg install python git sqlite openssh termux-api`).

## Required User Actions
1. **Before riding:** Verify PMIS shows **`Screen-off GPS: READY (All-the-time location + Unrestricted battery + Power Saving OFF)`** and give GPS ~30–60 s outdoors if Airplane Mode is ON (no A-GPS) before entering a train/tunnel.
2. Safe to delete the 5 old trials from the phone — full backups are stored locally in `data/field_recordings/sm_a326b_trials_20261206/` (gitignored).

## Immediate Next Steps
1. Verify continuous screen-off GPS on the next v0.3.0 EWL ride (with Power Saving OFF).
2. Build Phase 12 underground station sequence matcher using the saved TEL & EWL tunnel IMU datasets.
