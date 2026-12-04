# Benchmarks & Measured Performance (`BENCHMARKS.md`)

> [!IMPORTANT]
> **Current Status:** **No MRT field rides have been recorded yet.**  
> Short indoor stationary smoke tests on **Samsung `SM-A326B`** (`2026-12-03`) verified the 50 Hz software rate limiter (`49.82 Hz` accel, `49.99 Hz` gyro, `49.82 Hz` magnetometer/gravity/linear_accel over `17.929 s`, `684,032` bytes total SQLite snapshot) and end-to-end UI + on-device export + Python `compute_journey_metrics` / `motion_fsm_v0.1.0` compatibility. All OnePlus Nord 4 and MRT ride entries remain `[Pending Physical Measurement]`.

## 1. Phase 0 Device & Sensor Benchmarks (To Be Measured)

| Metric | Target / Reference | Measured (OnePlus Nord 4) | Conditions |
|---|---|---|---|
| Accelerometer achieved rate (target 50 Hz) | >= 98% completeness | `[Pending Physical Measurement]` | 30-min pocketed screen-off test |
| Gyroscope achieved rate (target 50 Hz) | >= 98% completeness | `[Pending Physical Measurement]` | 30-min pocketed screen-off test |
| GNSS fix interval (target 1 Hz) | ~1.0 s outdoor viaduct | `[Pending Physical Measurement]` | Stage A EWL viaduct ride |
| Screen-off survival duration | >= 60 min continuous | `[Pending Physical Measurement]` | OxygenOS battery exemptions applied |
| Battery drain per hour | < 5 percentage points/hr (aspirational) | `[Pending Physical Measurement]` | 1 Hz GPS + 50 Hz IMU |
| SQLite WAL storage growth per hour | Est. ~15–30 MB/hr at 50 Hz multi-sensor | `[Pending Physical Measurement]` | Measured via `StatFs` / DB file size |

## 2. Station Detection Benchmarks (To Be Measured Separately by Environment)

| Environment | Precision | Recall | Arrival Error (MAE) | Departure Error (MAE) | Passage Error (MAE) | Sample Size (`n` journeys) |
|---|---|---|---|---|---|---|
| Above-Ground (Stage A) | `[Pending]` | `[Pending]` | `[Pending]` | `[Pending]` | `[Pending]` | 0 |
| Underground (Stage B) | `[Pending]` | `[Pending]` | `[Pending]` | `[Pending]` | `[Pending]` | 0 |
| Mixed (Stage C) | `[Pending]` | `[Pending]` | `[Pending]` | `[Pending]` | `[Pending]` | 0 |

*(Synthetic software verification results are reported in `tests/synthetic/test_station_detection_synthetic.py` and are explicitly excluded from this physical benchmark table.)*
