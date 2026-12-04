# Phase 0: Hardware Capability Audit (`HARDWARE_AUDIT.md`)

> [!IMPORTANT]
> **Evidence Classification Notice:** No physical smartphone is connected to the development host (`adb` is not installed and no device dump has been collected). Every specification below is tagged as `[Manufacturer Claim]`, `[Officially Documented]`, or `[Unverified — Physical Audit Required]`. Do not treat preliminary specifications as measured device truth until [adb_device_audit.py](../tools/device_audit/adb_device_audit.py) or [termux_device_audit.sh](../tools/device_audit/termux_device_audit.sh) has been executed on the target smartphone.

## 1. Preliminary Candidate Device Profile (OnePlus Nord 4)

| Attribute | Preliminary Value | Evidence Status | Notes / Verification Method |
|---|---|---|---|
| Marketing Name | OnePlus Nord 4 | `[Unverified — Physical Audit Required]` | Verify `ro.product.model` & `ro.product.device` (regional variants e.g. CPH2661 / CPH2663) |
| SoC | Qualcomm Snapdragon 7+ Gen 3 (SM7675, 4 nm) | `[Manufacturer Claim]` | Verify `ro.soc.model`, `ro.board.platform`, `/proc/cpuinfo` |
| CPU Architecture & ISA | ARMv9 64-bit (`aarch64`, `arm64-v8a`) | `[Manufacturer Claim]` | Verify `ro.product.cpu.abilist` & `/proc/cpuinfo` `Features` |
| CPU Core Configuration | Octa-core: 1x Cortex-X4 @ 2.8 GHz, 4x Cortex-A720 @ 2.6 GHz, 3x Cortex-A520 @ 1.9 GHz | `[Manufacturer Claim]` | Verify `/sys/devices/system/cpu/cpu*/cpufreq/cpuinfo_max_freq` |
| GPU | Qualcomm Adreno 732 (~950 MHz) | `[Manufacturer Claim]` | Verify `dumpsys SurfaceFlinger` / OpenGL ES / Vulkan device properties |
| Vulkan / OpenCL | Vulkan 1.x expected; OpenCL vendor driver (`libOpenCL.so`) availability varies by OEM | `[Unverified — Physical Audit Required]` | Verify `pm list features` (`android.hardware.vulkan.*`) and `/vendor/lib64/libOpenCL.so` |
| NPU / AI Accelerator | Qualcomm Hexagon NPU (HTP) | `[Manufacturer Claim]` | Verify `/vendor/lib64/libcdsprpc.so`, QNN/SNPE/TFLite/LiteRT/llama.cpp Hexagon support |
| Physical RAM | 8 GB / 12 GB / 16 GB LPDDR5X (SKU-dependent) | `[Unverified — Physical Audit Required]` | Verify `/proc/meminfo` `MemTotal` |
| Available RAM (Normal Use) | Unknown | `[Unverified — Physical Audit Required]` | Verify `dumpsys meminfo` under typical daily apps |
| Storage Capacity & Type | 128 GB (UFS 3.1) or 256 / 512 GB (UFS 4.0) | `[Unverified — Physical Audit Required]` | Verify `df -h /data` & sequential/random I/O benchmark |
| Battery Capacity & Health | 5,500 mAh dual-cell Li-Po (manufacturer spec); condition unknown | `[Manufacturer Claim]` | Verify `dumpsys battery` (`charge_counter`, `health`, `temperature`, `cycle_count`) |
| Thermal Throttling Behavior | Aluminum unibody (affects passive heat dissipation) | `[Unverified — Physical Audit Required]` | Measure sustained sensor/CPU/LLM thermal curve on physical unit |

## 2. Wireless, GNSS, and External Connectivity

| Subsystem | Preliminary Capability | Evidence Status | PMIS Relevance & Verification |
|---|---|---|---|
| GNSS Constellations | GPS (L1+L5), Galileo (E1+E5a), GLONASS (G1), BeiDou, QZSS, NavIC/SBAS | `[Manufacturer Claim]` | Dual-band L1+L5 reduces urban canyon multipath on above-ground MRT viaducts; verify via `GPSTest` & `dumpsys location` |
| Raw GNSS Measurements | Android `GnssMeasurementsEvent` support unknown (mandatory API >= 24 for raw pseudoranges on some chipsets, carrier phase optional) | `[Unverified — Physical Audit Required]` | Verify via `GPSTest` -> Settings/Status (`Raw Measurements`, `ADR/Carrier Phase`) |
| Wi-Fi | Wi-Fi 6 (802.11 a/b/g/n/ac/ax), 2.4 GHz + 5 GHz | `[Manufacturer Claim]` | Subject to Android 4 scans / 2 min throttling unless developer toggle disabled |
| Cellular | Dual-SIM 5G NR / 4G LTE | `[Manufacturer Claim]` | Verify `TelephonyManager.allCellInfo` access with `ACCESS_FINE_LOCATION` |
| Bluetooth | Bluetooth 5.4 + BLE | `[Manufacturer Claim]` | Future Module F external BLE instruments (ESP32, GNSS) |
| NFC | Present | `[Manufacturer Claim]` | Potential future station/asset tag workflows |
| USB OTG / Display | USB Type-C 2.0 (USB OTG expected; DisplayPort Alt Mode unlikely on USB 2.0) | `[Manufacturer Claim]` / `[Unverified]` | Verify `android.hardware.usb.host` via `pm list features` |
| Barometer | **Absent** | `[Manufacturer Claim]` | Critical: M-Loc pressure-based underground detection is NOT usable if absent; verify via `dumpsys sensorservice` |
| Chassis Material Note | Aluminum metal unibody with glass/plastic upper antenna window | `[Manufacturer Claim]` | Check magnetometer/compass hard-iron bias & GNSS antenna orientation in pocket |

## 3. Measured Device Audit — Samsung `SM-A326B` (`[Independently Verified]`)

Captured via live USB ADB on connected Samsung `SM-A326B` (`2026-12-03T07:40:55Z`):

| Attribute | Measured Value | Evidence Status |
|---|---|---|
| Manufacturer / Brand / Model | `samsung` / `samsung` / `SM-A326B` (`a32x` / `a32xxx`) | `[Independently Verified]` |
| SoC / Platform | MediaTek `MT6853V/NZA` (`mt6853`, 8 CPU cores, `arm64-v8a`/`armeabi-v7a`) | `[Independently Verified]` |
| Android / Build / Kernel | Android `13` (SDK `33`, `TP1A.220624.014.A326BXXSECYB5`, patch `2025-02-01`), Linux `4.14.186` | `[Independently Verified]` |
| RAM | `7,738,132 kB` (~7.38 GiB) total; `4,681,908 kB` available | `[Independently Verified]` |
| `/data` Storage | `115,447,808 kB` (~110.1 GiB) total; `35,349,016 kB` (~33.7 GiB) available | `[Independently Verified]` |
| GPU / Compute APIs | Vulkan supported (`true`); `libOpenCL.so` present (`true`) | `[Independently Verified]` |
| Battery Telemetry | `85%`, `30.2 °C`, `4073 mV`, `2,504,100 uAh` charge counter | `[Independently Verified]` |
| Wireless / I/O | GPS (`true`), Wi-Fi (`true`), BLE (`true`), NFC (`true`), USB Host (`true`), IR Blaster (`false`) | `[Independently Verified]` |
| Virtualization (AVF) | `android.software.virtualization_framework`: `false` | `[Independently Verified]` |
| Barometer | **Absent** (`android.sensor.pressure` not present in 33-sensor list) | `[Independently Verified]` |
| Location Setting at Audit | `[u0] false` (system Location toggle currently OFF) | `[Independently Verified]` |

## 4. Physical Audit Procedure (For OnePlus Nord 4 or Any Additional Device)

Run the read-only diagnostic script in [tools/device_audit/README.md](../tools/device_audit/README.md):
1. **Via ADB (from Windows):** `python tools/device_audit/adb_device_audit.py --save-dumps data/field_recordings/nord4_dumps --out data/field_recordings/nord4_audit.json`
2. **Via Termux (on smartphone):** `bash tools/device_audit/termux_device_audit.sh > nord4_termux_audit.json`

Once collected on the OnePlus Nord 4, update Section 1 above by replacing `[Unverified — Physical Audit Required]` cells with `[Independently Verified]` measurements and exact timestamps.
