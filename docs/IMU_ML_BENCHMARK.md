# On-Device IMU ML Stop Classifier Benchmark (`imu_ml_gbdt_v1.1.0`)

- **Trained:** `2026-12-12T16:41:41.831534+00:00`
- **Model:** `GradientBoostingClassifier(n_estimators=40, max_depth=3, lr=0.08)` exported as pure JSON (`17766 bytes`, `18` features, per-ride equal-weight class balance)
- **Dataset:** `6398` clean GPS-labeled 1 s windows (`stop=1772`, `move=4626`) across 6 `SM-A326B` EWL rides (including `Dec12` with `EW3->EW1` pocket mode)

## Leave-One-Ride-Out (LORO) Cross-Validation

| Held-out Ride | Samples (s) | ROC-AUC | F1 | Accuracy | Precision | Recall |
|---|---:|---:|---:|---:|---:|---:|
| Dec03 | 367 | 0.9718 | 0.8312 | 0.9292 | 0.7356 | 0.9552 |
| Dec05_AM | 275 | 0.8997 | 0.7475 | 0.8182 | 0.6667 | 0.8506 |
| Dec07 | 520 | 0.9472 | 0.7988 | 0.8673 | 0.9320 | 0.6990 |
| Dec08 | 1366 | 0.8506 | 0.5679 | 0.7950 | 0.4855 | 0.6840 |
| Dec10 | 1063 | 0.9597 | 0.8253 | 0.9116 | 0.8073 | 0.8441 |
| Dec12 | 2807 | 0.9488 | 0.8195 | 0.8771 | 0.7669 | 0.8798 |
| **Mean** | — | **0.9296** | **0.7650** | **0.8664** | — | — |

## Top Feature Importances

- `lin_med11_rel`: `0.4632`
- `lin_med5_raw`: `0.1315`
- `mag_std_med5`: `0.0700`
- `mag_vec_std_med5`: `0.0686`
- `lin_min5_ratio`: `0.0629`
- `lin_slope_5s`: `0.0628`
- `mag_std_ratio`: `0.0308`
- `steps_5s`: `0.0272`
- `gyro_med5`: `0.0256`
- `mag_delta_med5`: `0.0157`
