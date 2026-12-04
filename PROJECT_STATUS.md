# Project Status (PROJECT_STATUS.md)

**Last Updated:** 2026-12-04  
**Repository:** `https://github.com/CoastCoder143/PMIS`

## Current Development Phase
Phase 0–9 operational milestone verified end-to-end on connected **Samsung `SM-A326B`** with **Termux + Termux:API** installed; ready for Stage A outdoor MRT field ride and/or OnePlus Nord 4 USB connection.

## Completed Work
- **Repository & Governance:** Initialized Git repo (`main`), Apache-2.0 `LICENSE`, `AGENTS.md`, `DECISIONS.md` (ADR-001 through ADR-007), `ROADMAP.md`, `KNOWN_ISSUES.md`, `CHANGELOG.md`, `.gitignore`.
- **Portable Android Toolchain:** Installed Temurin JDK `17.0.21.1+2`, Android SDK `platforms;android-35` + `build-tools;35.0.0` + `platform-tools` (`adb`), and Gradle `8.10.2` under `%USERPROFILE%\Android\toolchain\`.
- **Android Build, Unit Tests & Device Installation:**
  - `.\gradlew.bat test assembleDebug --no-daemon` succeeded (`BUILD SUCCESSFUL`), passing `:core:test` and `:modules:mrt:test` and producing `android/app/build/outputs/apk/debug/app-debug.apk` (`12,901,978` bytes).
  - Installed `org.pmis.app` onto connected **Samsung `SM-A326B`** (Android 13 / SDK 33).
- **Live End-to-End Physical UI & Recording Test (`SM-A326B`):**
  - Drove real UI via `uiautomator`: `HardwareDiagnosticsActivity` (33 sensors, `Barometer Present: false`), `MrtRecordingActivity` (`Start` -> `17.929 s` foreground service -> `Manual Station Confirm` -> `Stop`), and `JourneyReviewActivity` (`Export Latest Journey`), with **zero `AndroidRuntime` errors**.
  - Verified 50 Hz software rate limiter on `LSM6DSL`: `accelerometer` `49.82 Hz` (`886` samples), `gyroscope` `49.99 Hz` (`888` samples), `gravity` / `linear_acceleration` / `magnetometer` `49.82 Hz` (`885` each), `4` telemetry rows, `1` manual confirmation, and all 5 on-device export files (`CSV`, `GeoJSON`, `GPX`, `SQLite`).
  - Pulled SQLite DB (`data/field_recordings/sm_a326b_smoke_test/`) and verified `compute_journey_metrics` + `motion_fsm_v0.1.0` (`50.02 Hz` estimated, `17.0 s` stationary window detected).
- **Device Cleanup & Mobile Linux (`SM-A326B`):**
  - Reclaimed **~30.4 GiB** (`31,869,604 KB`) by removing Tier A (18), Tier B (15), non-sensitive Group A (93), and Group B + `fakegps` (20) packages + `pm trim-caches` (`63 GB` free / `43%` used).
  - Installed official GitHub-signed **Termux (`v0.118.3`, arm64-v8a)** and **Termux:API (`v0.53.0`)** and pushed `termux_device_audit.sh` to `/storage/emulated/0/Download/`.
- **Official Singapore MRT Reference Database & Python Core:** Built & validated `150` canonical MRT stations (`145` operational) and `336` directional edges (`0` errors); `21/21` Python `unittest` cases pass.

## Pending / Physical Verification Needed
- **Stage A outdoor/above-ground MRT field ride** (to verify live 1 Hz GNSS fixes, station proximity/CPA passage detection, and screen-off survival on a moving train).
- **OnePlus Nord 4** USB ADB hardware audit & APK installation (currently paired only via Bluetooth).
- First-time Termux package installation (`pkg update && pkg upgrade && pkg install python git sqlite openssh termux-api`).

## Required User Actions
1. **In Termux on `SM-A326B`:** Open **Termux** and run `pkg update && pkg upgrade -y && pkg install -y python git sqlite openssh termux-api`.
2. **Stage A Field Test:** Ride an above-ground EWL section (e.g., `EW24`–`EW18`) with **Location ON**, screen locked, and export the journey per [docs/FIELD_TESTING.md](docs/FIELD_TESTING.md).
3. **Optional OnePlus Nord 4:** Connect via USB with USB Debugging enabled if you also want PMIS & Termux installed there.

## Immediate Next Steps
1. Process your first Stage A outdoor EWL field recording with `tools/export/process_journey.py` and validate GPS passage/arrival/departure accuracy.
2. Audit and install on OnePlus Nord 4 once connected over USB.
