# Installation & Build Guide (`INSTALLATION.md`)

## 1. Windows Analysis & Data Pipeline Setup (Ready on Current Host)

The Windows host already has Python 3.14.10 and all required geospatial/scientific packages (`geopandas`, `pyproj`, `shapely`, `pyogrio`, `pandas`, `numpy`, `scipy`, `matplotlib`, `httpx`, `openpyxl`).

```powershell
cd <PMIS-repo-root>
$env:PYTHONPATH = "python"

# Refresh official Singapore MRT reference database
python tools/import_mrt_data/fetch_sources.py
python tools/import_mrt_data/build_mrt_database.py
python tools/import_mrt_data/validate_mrt_database.py

# Run all automated tests
python -m unittest discover -s tests -v
```

*(Optional)* Install `pmis` in editable mode:
```powershell
python -m pip install --no-build-isolation -e python
```

## 2. Building & Installing the Native PMIS Android App (Requires JDK 17 + Android SDK)

> [!IMPORTANT]
> The current Windows host does **not** have Java (`jdk-17`), Gradle, `adb`, or the Android SDK installed. Install those free tools first before compiling the APK.

1. **Install Eclipse Temurin JDK 17** (FOSS, GPLv2+CE): https://adoptium.net/temurin/releases/?version=17
2. **Install Android Studio** (Apache-2.0 IDE + SDK Manager) or **Android Command-Line Tools** + **Platform-Tools (`adb`)**, and accept SDK Platform 35 + Build-Tools 35.0.0.
3. **Configure Gradle Wrapper & Build:**
   ```powershell
   cd <PMIS-repo-root>\android
   # If gradlew.bat is not yet generated, initialize wrapper with system gradle or Android Studio sync:
   gradle wrapper --gradle-version 8.10.2
   .\gradlew.bat test assembleDebug
   ```
4. **Sideload via USB Debugging:**
   ```powershell
   adb devices
   adb install -r app\build\outputs\apk\debug\app-debug.apk
   ```

## 3. Day-1 FOSS Field Collection Option (Zero Build Required)

While the Android SDK is being installed (or to verify sensors immediately), you can collect real physical MRT rides today using established FOSS Android apps from F-Droid / GitHub:
- **phyphox** (GPL-3.0, F-Droid / Play Store): Run **Accelerometer + Location (GPS)** experiment, export as **CSV (ZIP)**, and import into PMIS via:
  ```powershell
  python tools/export/process_journey.py --db data/field_recordings/my_rides.pmis.sqlite --import-phyphox path\to\ride.zip --journey-id ride_01 --line EWL --export-dir data/field_recordings/exports/ride_01
  ```
- **GPSTest** (Apache-2.0, F-Droid / GitHub): Verify L1+L5 GNSS availability and Raw GNSS Measurements on the OnePlus Nord 4.
- **Termux** (GPL-3.0, **GitHub / F-Droid only**): Run `tools/device_audit/termux_device_audit.sh`.
