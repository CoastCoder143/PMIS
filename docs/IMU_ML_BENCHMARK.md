# On-Device IMU ML Stop Classifier Benchmark (`imu_ml_gbdt_v1.0.0`)

- **Trained:** `2026-12-11T17:40:14.620340+00:00`
- **Model:** `GradientBoostingClassifier(n_estimators=40, max_depth=3, lr=0.08)` exported as pure JSON (`17288 bytes`)
- **Dataset:** `3591` clean GPS-labeled 1 s windows (`stop=882`, `move=2709`) across 5 `SM-A326B` EWL rides

## Leave-One-Ride-Out (LORO) Cross-Validation

| Held-out Ride | Samples (s) | ROC-AUC | F1 | Accuracy | Precision | Recall |
|---|---:|---:|---:|---:|---:|---:|
| Dec03 | 367 | 0.9739 | 0.7901 | 0.9074 | 0.6737 | 0.9552 |
| Dec05_AM | 275 | 0.8908 | 0.7437 | 0.8145 | 0.6607 | 0.8506 |
| Dec07 | 520 | 0.9156 | 0.8110 | 0.8673 | 0.8757 | 0.7551 |
| Dec08 | 1366 | 0.8715 | 0.6264 | 0.8097 | 0.5105 | 0.8104 |
| Dec10 | 1063 | 0.9248 | 0.7544 | 0.8824 | 0.7805 | 0.7300 |
| **Mean** | — | **0.9153** | **0.7451** | **0.8563** | — | — |

## Top Feature Importances

- `lin_med11_rel`: `0.3086`
- `lin_med5_raw`: `0.2931`
- `mag_std_med5`: `0.1151`
- `lin_slope_5s`: `0.0621`
- `lin_min5_ratio`: `0.0527`
- `gyro_med5`: `0.0321`
- `mag_delta_max5`: `0.0305`
- `mag_std_ratio`: `0.0289`
