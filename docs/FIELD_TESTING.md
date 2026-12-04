# Physical Device Audit & Field Testing Procedure (`FIELD_TESTING.md`)

## 1. Pre-Flight: Phase 0 Hardware Audit (OnePlus Nord 4)

Before MRT field rides, establish exact device hardware and sensor capabilities:
1. Enable Developer Options (`Settings -> About device -> Version -> tap Build number 7x`) and turn on **USB debugging**.
2. Connect the phone to Windows and run:
   ```powershell
   python tools/device_audit/adb_device_audit.py --save-dumps data/field_recordings/nord4_dumps --out data/field_recordings/nord4_audit.json
   ```
   *(Or run `bash tools/device_audit/termux_device_audit.sh` inside Termux from F-Droid/GitHub.)*
3. Also open **GPSTest** outdoors to record whether `Raw Measurements`, `L5`, and `Galileo E5a` appear.

## 2. OxygenOS 14 / 15 Screen-Off Preparation (Critical)

OnePlus OxygenOS aggressively throttles background apps after screen-off. Configure the recording app (`PMIS` or `phyphox`) **before** boarding:
1. `Settings -> Apps -> App management -> [App] -> Battery usage`:
   - Enable **Allow background activity** (and **Allow foreground activity** / **Allow auto launch** if listed).
   - Disable **Pause app activity if unused**.
2. `Settings -> Battery -> More settings -> Optimise battery use -> [App]`: select **Don't optimise**.
3. Open **Recent Apps**, tap the card menu (`⋮`), and tap **Lock** (padlock icon).
4. Grant **Precise Location** (`While using the app` — foreground service covers pocketed active sessions) and **Notifications**.

## 3. Stage A — Above-Ground East West Line Field Test

**Recommended Route:** `Jurong East (EW24)` $\leftrightarrow$ `Redhill (EW18)` (7 consecutive above-ground viaduct stations) or `Paya Lebar (EW8)` $\leftrightarrow$ `Pasir Ris (EW1)` (8 above-ground stations).

### Step-by-Step Procedure
1. Sit or stand away from metallic roof overhangs where possible (window seat ideal for baseline, pocket test for normal operation).
2. Open **PMIS -> MRT Mode**:
   - Select **Line:** `EWL`
   - Select **Direction:** `Auto-detect` (or specify `forward`/`reverse`)
   - *(Optional for first calibration ride)* Enable **Calibration Mode (Manual Ground Truth)**.
3. Tap **Start Recording** while at the boarding platform before train doors close.
4. Lock the screen (`Power` button) and place the smartphone in your trouser pocket or bag.
   - *(If in Calibration Mode, optionally tap **Manual Station Confirm** at doors-close / doors-open — note human reaction latency of ~1–3 s).*
5. Travel at least 4–6 consecutive stations.
6. After alighting at the destination station, unlock the phone and tap **Stop Recording**.
7. Go to **Journey History & Export -> Export Latest Journey** to write CSV, GeoJSON, GPX, and SQLite snapshot files.

### Returning Data to Windows for Analysis
Copy the exported folder (or `phyphox` `.zip`) into `data/field_recordings/` (ignored by Git) and run:
```powershell
$env:PYTHONPATH = "python"
python tools/export/process_journey.py --db data/field_recordings/pmis_field.pmis.sqlite --journey-id <id> --line EWL --export-dir data/field_recordings/exports/<id>
```
Inspect `<id>.gpkg` or `<id>.geojson` alongside `data/processed/mrt_station_footprints.geojson` in **QGIS**.

## 4. Subsequent Stages (After Stage A Validation)
- **Stage B — Underground:** North East Line (`NE12 Serangoon` $\leftrightarrow$ `NE18 Punggol Coast`) or Downtown Line; record 50 Hz IMU + system telemetry to inspect acceleration/deceleration/dwell signatures and verify zero false GPS fabrication.
- **Stage C — Mixed:** EWL (`EW18 Redhill` $\leftrightarrow$ `EW12 Bugis` across `EW17`–`EW13` underground tunnel transition).
- **Stage D — Challenging Conditions:** Crowded peak trains, active phone handling, bag vs trouser pocket, Changi Airport branch (`EW4 -> CG1 -> CG2`), and Circle Line Stage 6 loop (`CC28 -> CC29 -> CC30 -> CC31 -> CC32`).
