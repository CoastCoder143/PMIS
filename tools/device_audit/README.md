# Device Audit Toolkit (`tools/device_audit`)

Read-only tools for completing **Phase 0 — Comprehensive Smartphone Capability Audit** on the user's physical smartphone without rooting or modifying system partitions.

## Option A: ADB Audit from Windows (Recommended — Captures Full `dumpsys sensorservice`)

1. On the smartphone: `Settings -> About device -> Version` -> tap **Build number** 7 times.
2. Enable `Settings -> Additional settings -> Developer options -> USB debugging`.
3. Install Android SDK Platform-Tools on Windows (`adb`) and connect the phone via USB.
4. Run:
   ```powershell
   adb devices
   python tools/device_audit/adb_device_audit.py --save-dumps data/field_recordings/audit_dumps --out data/field_recordings/device_audit.json
   ```
5. Inspect the generated JSON against [hardware_inventory_schema.json](hardware_inventory_schema.json) and check whether any barometer (`android.sensor.pressure`), `libOpenCL.so`, or AVF features are reported.

## Option B: Offline Dump Parsing

To inspect the exact read-only commands before running them:
```powershell
python tools/device_audit/adb_device_audit.py --print-commands
```
If you run those commands manually and place the `.txt` outputs in a folder, parse them offline with:
```powershell
python tools/device_audit/adb_device_audit.py --parse-dir path\to\dumps --out device_audit.json
```

## Option C: On-Device Termux Audit (No PC Required)

1. Install **Termux** and **Termux:API** from F-Droid or GitHub Releases (do not use the deprecated Google Play Store build).
2. Copy or clone `termux_device_audit.sh` to the phone and run:
   ```bash
   bash termux_device_audit.sh ~/pmis_termux_audit.json
   ```
