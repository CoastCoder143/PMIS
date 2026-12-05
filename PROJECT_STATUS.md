# Project Status (PROJECT_STATUS.md)

**Last Updated:** 2026-12-05  
**Repository:** `https://github.com/CoastCoder143/PMIS`

## Current Development Phase
Stage A outdoor EWL field ride (`EW21` → `EW26` on Samsung `SM-A326B`) analyzed `[Independently Verified]`; `org.pmis.app` upgraded to **v0.2.0** (`gps_passage_v1.1.0` + `imu_dwell_v1.0.0` + screen-off GPS/battery readiness UI) and built locally on Windows; ready to sideload v0.2.0 APK via `adb install -r` and re-test screen-off GPS survival.

## Completed Work
- **Repository & Governance:** Initialized Git repo (`main`), Apache-2.0 `LICENSE`, `AGENTS.md`, `DECISIONS.md` (ADR-001 through ADR-008), `ROADMAP.md`, `KNOWN_ISSUES.md` (KI-001 through KI-008), `CHANGELOG.md`, `.gitignore`.
- **Portable Android Toolchain:** Installed Temurin JDK `17.0.21.1+2`, Android SDK `platforms;android-35` + `build-tools;35.0.0` + `platform-tools` (`adb`), and Gradle `8.10.2` under `%USERPROFILE%\Android\toolchain\`.
- **Stage A Outdoor EWL Field Ride Analysis (`SM-A326B`, `2026-12-03`):**
  - Analyzed real EWL journey `mrt_ewl_1796308224020_24182b` (`EW21` Buona Vista → `EW26` Lakeside, `836.4 s`, `382` GPS fixes, `209,048` 50 Hz IMU rows, `0` dropped samples, `82% → 81%` battery, `33.4–33.6 °C`).
  - Identified Samsung One UI screen-off GPS pausing (`122.6 s` and `321.5 s` gaps), Android re-stamped cached resume fixes (`speed_mps = null`), and the resulting false `0.0 m/s` `EW23` departure (`137 s` dwell).
  - Applied ADB Unrestricted battery whitelist (`dumpsys deviceidle whitelist +org.pmis.app`, standby bucket `5` EXEMPTED, `RUN_IN_BACKGROUND=allow`) on `SM-A326B`.
- **PMIS v0.2.0 Fixes, Android Build & Unit Tests:**
  - **Point 1 (Screen-Off GPS):** Added `ACCESS_BACKGROUND_LOCATION` and `REQUEST_IGNORE_BATTERY_OPTIMIZATIONS` to `AndroidManifest.xml` plus live screen-off GPS/battery status and guided setup button in `MrtRecordingActivity`.
  - **Point 2 (`gps_passage_v1.1.0`):** Updated Kotlin `GpsStationPassageDetector.kt` and Python `gps_station_detector.py` to reject post-gap re-stamped cached fixes, block false `0.0 m/s` post-gap departures, avoid CPA interpolation across gaps, and emit Kotlin `missing_station` events.
  - **Point 3 (`imu_dwell_v1.0.0`):** Added field-calibrated streaming 50 Hz `ImuStopDetector.kt` wired into `MrtRecordingService.kt`, plus Python `detect_imu_dwells` and `fuse_gps_and_imu_dwells` (validated on the real EWL ride: cleanly recovers `EW23` true departure, `EW24` Jurong East, and `EW25` Chinese Garden).
  - `.\gradlew.bat test assembleDebug --no-daemon` succeeded (`BUILD SUCCESSFUL`), passing `:core:test` and `:modules:mrt:test` and building `android/app/build/outputs/apk/debug/app-debug.apk` (`v0.2.0`).
  - `23/23` Python `unittest` cases pass.
- **Device Cleanup & Mobile Linux (`SM-A326B`):**
  - Reclaimed **~30.4 GiB** (`31,869,604 KB`) by removing Tier A (18), Tier B (15), non-sensitive Group A (93), and Group B + `fakegps` (20) packages + `pm trim-caches` (`63 GB` free / `43%` used).
  - Installed official GitHub-signed **Termux (`v0.118.3`, arm64-v8a)** and **Termux:API (`v0.53.0`)** and pushed `termux_device_audit.sh` to `/storage/emulated/0/Download/`.
- **Official Singapore MRT Reference Database & Python Core:** Built & validated `150` canonical MRT stations (`145` operational) and `336` directional edges (`0` errors).

## Pending / Physical Verification Needed
- **Install v0.2.0 APK on `SM-A326B` (and/or OnePlus Nord 4)** via `adb install -r android/app/build/outputs/apk/debug/app-debug.apk`.
- **Stage A Follow-Up Field Ride (v0.2.0):** Grant **Allow all the time** location + **Unrestricted** battery via the in-app button, lock screen during an EWL ride, and confirm continuous 1 Hz GPS + live `imu_stop_arrival`/`imu_stop_departure` events.
- **Stage B Underground Field Ride** (CCL/DTL/NEL/TEL) to validate `imu_dwell_v1.0.0` underground and calibrate Phase 12 HMM sequence matching.
- **OnePlus Nord 4 (`CPH2663`)** USB ADB hardware audit & APK installation.
- First-time Termux package installation (`pkg update && pkg upgrade && pkg install python git sqlite openssh termux-api`).

## Required User Actions
1. **Plug in `SM-A326B` (or OnePlus Nord 4)** via USB to install `app-debug.apk` (`v0.2.0`) via ADB.
2. **In PMIS v0.2.0 on the phone:** Open **MRT Recording** → tap **Fix Screen-Off GPS & Battery** to grant *Allow all the time* location and *Unrestricted* battery, and confirm PMIS is in Samsung's *Never sleeping apps*.
3. **Run Stage A v0.2.0 verification ride** with screen locked and export the journey.

## Immediate Next Steps
1. Sideload `v0.2.0` APK onto connected phone and verify screen-off GPS continuity.
2. Collect Stage B underground ride and begin Phase 12 HMM underground station matcher.
