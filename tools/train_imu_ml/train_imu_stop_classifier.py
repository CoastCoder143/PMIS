#!/usr/bin/env python3
"""Train a tiny causal on-device Gradient Boosted Decision Tree (GBDT) IMU stop classifier.

Generates:
  - data/processed/imu_stop_gbdt_v1.json
  - android/app/src/main/assets/imu_stop_gbdt_v1.json
  - docs/IMU_ML_BENCHMARK.md

Usage:
  python tools/train_imu_ml/train_imu_stop_classifier.py
"""

from __future__ import annotations

import datetime as dt
import json
import math
import sqlite3
from pathlib import Path
from typing import Any

import numpy as np
from sklearn.ensemble import GradientBoostingClassifier
from sklearn.metrics import accuracy_score, f1_score, precision_score, recall_score, roc_auc_score
from sklearn.utils.class_weight import compute_sample_weight

REPO_ROOT = Path(__file__).resolve().parents[2]
MODEL_VERSION = "imu_ml_gbdt_v1.1.0"

FEATURE_NAMES = [
    "lin_med5_rel",
    "lin_med5_ratio75",
    "lin_med11_rel",
    "lin_med5_raw",
    "lin_std5_ratio",
    "lin_min5_ratio",
    "lin_slope_5s",
    "gyro_med5",
    "gyro_is_handling",
    "mag_std_med5",
    "mag_std_max5",
    "mag_std_ratio",
    "mag_delta_max5",
    "steps_5s",
    "mag_vec_std_med5",
    "mag_vec_std_max5",
    "mag_vec_std_ratio",
    "mag_delta_med5",
]

TRAINING_RIDES = [
    (
        "Dec03",
        REPO_ROOT / "data/field_recordings/sm_a326b_backup_20261205/files/exports/mrt_ewl_1796308224020_24182b/pmis_local.pmis.sqlite",
        "mrt_ewl_1796308224020_24182b",
    ),
    (
        "Dec05_AM",
        REPO_ROOT / "data/field_recordings/sm_a326b_trials_20261206/databases/pmis_local.pmis.sqlite",
        "mrt_ewl_1796436577961_ab2391",
    ),
    (
        "Dec07",
        REPO_ROOT / "data/field_recordings/sm_a326b_ew24_ew1_20261212/databases/pmis_local.pmis.sqlite",
        "mrt_auto_1796604482082_b85ca9",
    ),
    (
        "Dec08",
        REPO_ROOT / "data/field_recordings/sm_a326b_ew24_ew1_20261212/databases/pmis_local.pmis.sqlite",
        "mrt_auto_1796726305970_5c246e",
    ),
    (
        "Dec10",
        REPO_ROOT / "data/field_recordings/sm_a326b_ew24_ew1_20261212/databases/pmis_local.pmis.sqlite",
        "mrt_auto_1796898149390_85cb87",
    ),
    (
        "Dec12",
        REPO_ROOT / "data/field_recordings/sm_a326b_ew26_ew1_20261213/databases/pmis_local.pmis.sqlite",
        "mrt_auto_1797042545835_a76aba",
    ),
]


def _haversine_m(lat1: float, lon1: float, lat2: float, lon2: float) -> float:
    r = 6371000.0
    p1, p2 = math.radians(lat1), math.radians(lat2)
    dp, dl = math.radians(lat2 - lat1), math.radians(lon2 - lon1)
    a = math.sin(dp / 2.0) ** 2 + math.cos(p1) * math.cos(p2) * math.sin(dl / 2.0) ** 2
    return 2.0 * r * math.asin(math.sqrt(a))


def extract_ride_features(db_path: Path, journey_id: str) -> tuple[np.ndarray, np.ndarray, list[int], list[int]]:
    """Extract causal 1-second IMU feature vectors and GPS-derived binary stop labels."""
    conn = sqlite3.connect(db_path)
    try:
        rows = conn.execute(
            "SELECT sensor_type, utc_epoch_ms, elapsed_realtime_ns, x, y, z "
            "FROM motion_observations WHERE journey_id=? ORDER BY elapsed_realtime_ns",
            (journey_id,),
        ).fetchall()
        locs = conn.execute(
            "SELECT utc_epoch_ms, elapsed_realtime_ns, latitude, longitude, accuracy_m, speed_mps "
            "FROM location_observations WHERE journey_id=? AND provider='gps' AND is_fresh=1 AND accuracy_m<=15 "
            "ORDER BY elapsed_realtime_ns",
            (journey_id,),
        ).fetchall()
    finally:
        conn.close()

    lin_rows = [r for r in rows if r[0] == "linear_acceleration"]
    origin = int(lin_rows[0][2])
    steps = [int(r[2]) for r in rows if r[0] == "step_detector"]
    l_by: dict[int, list[float]] = {}
    g_by: dict[int, list[float]] = {}
    m_by: dict[int, list[float]] = {}
    mxyz_by: dict[int, list[tuple[float, float, float]]] = {}
    sec_ts: dict[int, tuple[int, int]] = {}

    for st, u, e, x, y, z in rows:
        sec = (int(e) - origin) // 1_000_000_000
        if sec < 0:
            continue
        fx, fy, fz = float(x), float(y), float(z)
        mag = math.sqrt(fx * fx + fy * fy + fz * fz)
        if st == "linear_acceleration":
            l_by.setdefault(sec, []).append(mag)
            sec_ts[sec] = (int(u), int(e))
        elif st == "gyroscope":
            g_by.setdefault(sec, []).append(mag)
        elif st == "magnetometer":
            m_by.setdefault(sec, []).append(mag)
            mxyz_by.setdefault(sec, []).append((fx, fy, fz))

    gps_label: dict[int, int] = {}
    prev = None
    for u, e, lat, lon, acc, spd in locs:
        eff = float(spd) if spd is not None else None
        if prev is not None:
            dt_s = (int(e) - int(prev[1])) / 1e9
            if 0.5 <= dt_s <= 5.0 and (eff is None or eff < 0.5):
                d = _haversine_m(float(prev[2]), float(prev[3]), float(lat), float(lon))
                if d / dt_s >= 3.0:
                    eff = d / dt_s
        prev = (u, e, lat, lon, acc, spd)
        sec = (int(e) - origin) // 1_000_000_000
        if sec >= 0 and eff is not None:
            if eff <= 0.4:
                gps_label[sec] = 1
            elif eff >= 2.0:
                gps_label[sec] = 0

    secs = sorted(l_by.keys())
    raw_lmean: list[float] = []
    raw_lstd: list[float] = []
    raw_mmean: list[float] = []
    raw_mstd: list[float] = []
    raw_mvstd: list[float] = []
    raw_gyro: list[float] = []
    hist_med5: list[float] = []
    nw_meds: list[float] = []
    nw_stds: list[float] = []
    nw_mstds: list[float] = []
    nw_mvstds: list[float] = []
    X_all: list[list[float]] = []
    y_all: list[int] = []
    sec_list: list[int] = []
    utc_list: list[int] = []
    sp = 0

    for idx, sec in enumerate(secs):
        lv = l_by[sec]
        gv = g_by.get(sec, [0.0])
        mv = m_by.get(sec, [45.0])
        mxyz = mxyz_by.get(sec, [])
        u, e = sec_ts[sec]
        lm = sum(lv) / len(lv)
        ls = float(np.std(lv)) if len(lv) > 1 else 0.0
        gm = sum(gv) / len(gv)
        mm = sum(mv) / len(mv)
        ms = float(np.std(mv)) if len(mv) > 2 else 0.0
        if len(mxyz) > 2:
            vx = float(np.var([p[0] for p in mxyz]))
            vy = float(np.var([p[1] for p in mxyz]))
            vz = float(np.var([p[2] for p in mxyz]))
            mvs = math.sqrt(max(0.0, vx + vy + vz))
        else:
            mvs = 0.0

        while sp < len(steps) and steps[sp] < e - 5_000_000_000:
            sp += 1
        st5 = 0
        kp = sp
        while kp < len(steps) and steps[kp] <= e:
            st5 += 1
            kp += 1

        raw_lmean.append(lm)
        raw_lstd.append(ls)
        raw_mmean.append(mm)
        raw_mstd.append(ms)
        raw_mvstd.append(mvs)
        raw_gyro.append(gm)

        lm5 = float(np.median(raw_lmean[max(0, idx - 4) : idx + 1]))
        lm11 = float(np.median(raw_lmean[max(0, idx - 10) : idx + 1]))
        ls5 = float(np.median(raw_lstd[max(0, idx - 4) : idx + 1]))
        lmin5 = min(raw_lmean[max(0, idx - 4) : idx + 1])
        gm5 = float(np.median(raw_gyro[max(0, idx - 4) : idx + 1]))
        ms5 = float(np.median(raw_mstd[max(0, idx - 4) : idx + 1]))
        msmax5 = max(raw_mstd[max(0, idx - 4) : idx + 1])
        mvs5 = float(np.median(raw_mvstd[max(0, idx - 4) : idx + 1]))
        mvsmax5 = max(raw_mvstd[max(0, idx - 4) : idx + 1])
        deltas = [abs(raw_mmean[k] - raw_mmean[k - 1]) for k in range(max(1, idx - 4), idx + 1)]
        md5 = max(deltas) if deltas else 0.0
        mdmed5 = float(np.median(deltas)) if deltas else 0.0

        is_walk = (st5 >= 2) or (lm >= 1.15 and gm < 0.35)
        is_hand = (not is_walk) and gm >= 0.35 and ms < 4.5
        if not is_walk and not is_hand:
            nw_meds.append(lm5)
            nw_stds.append(ls5)
            nw_mstds.append(ms5)
            nw_mvstds.append(mvs5)

        w240 = nw_meds[-240:]
        if len(w240) >= 30:
            p15 = float(np.percentile(w240, 15))
            p75 = float(np.percentile(w240, 75))
            sp75 = float(np.percentile(nw_stds[-240:], 75))
            mp75 = float(np.percentile(nw_mstds[-240:], 75))
            mvp75 = float(np.percentile(nw_mvstds[-240:], 75))
        else:
            p15, p75, sp75, mp75, mvp75 = 0.12, 0.38, 0.20, 2.5, 4.5

        prev5 = hist_med5[-5] if len(hist_med5) >= 5 else lm5
        hist_med5.append(lm5)

        feat = [
            (lm5 - p15) / max(0.05, p75 - p15),
            lm5 / max(0.05, p75),
            (lm11 - p15) / max(0.05, p75 - p15),
            lm5,
            ls5 / max(0.03, sp75),
            lmin5 / max(0.05, p75),
            (lm5 - prev5) / max(0.05, p75),
            gm5,
            1.0 if is_hand else 0.0,
            ms5,
            msmax5,
            ms5 / max(0.5, mp75),
            md5,
            float(st5),
            mvs5,
            mvsmax5,
            mvs5 / max(0.5, mvp75),
            mdmed5,
        ]
        X_all.append(feat)
        sec_list.append(sec)
        utc_list.append(u)
        lbl = gps_label.get(sec, -1)
        if lbl == 1 and st5 >= 2:
            lbl = 0
        y_all.append(lbl)

    return np.array(X_all, dtype=float), np.array(y_all, dtype=int), sec_list, utc_list


def _export_gbdt_json(clf: GradientBoostingClassifier, loro_metrics: dict[str, Any]) -> dict[str, Any]:
    init_logit = float(clf.init_.class_prior_[1] if hasattr(clf.init_, "class_prior_") else 0.0)
    # Use clf._raw_predict_init on a zero vector to get exact initial prior log-odds regardless of sklearn version
    init_logit = float(clf._raw_predict_init(np.zeros((1, len(FEATURE_NAMES))))[0, 0])
    trees_out = []
    for est_arr in clf.estimators_:
        t = est_arr[0].tree_
        trees_out.append({
            "feature": [int(x) for x in t.feature.tolist()],
            "threshold": [round(float(x), 6) for x in t.threshold.tolist()],
            "left": [int(x) for x in t.children_left.tolist()],
            "right": [int(x) for x in t.children_right.tolist()],
            "value": [round(float(v[0][0]), 6) for v in t.value.tolist()],
        })
    return {
        "model_version": MODEL_VERSION,
        "trained_at_utc": dt.datetime.now(dt.timezone.utc).isoformat(),
        "feature_names": FEATURE_NAMES,
        "init_logit": round(init_logit, 6),
        "learning_rate": float(clf.learning_rate),
        "enter_prob": 0.58,
        "exit_prob": 0.38,
        "min_dwell_s": 10,
        "merge_gap_s": 32,
        "loro_metrics": loro_metrics,
        "trees": trees_out,
    }


def _per_ride_balanced_weights(
    ride_keys: list[str],
    data: dict[str, tuple[np.ndarray, np.ndarray, list[int], list[int]]],
) -> tuple[np.ndarray, np.ndarray, np.ndarray]:
    """Assemble training matrices with equal total weight per ride so long rides do not dominate shorter ones."""
    Xs, ys, ws = [], [], []
    for k in ride_keys:
        mask = data[k][1] >= 0
        xk = data[k][0][mask]
        yk = data[k][1][mask]
        wk = compute_sample_weight("balanced", yk)
        wk = wk / wk.sum() * 1000.0
        Xs.append(xk)
        ys.append(yk)
        ws.append(wk)
    return np.vstack(Xs), np.concatenate(ys), np.concatenate(ws)


def main() -> None:
    data = {}
    for name, dbp, jid in TRAINING_RIDES:
        if not dbp.exists():
            raise FileNotFoundError(f"Missing field DB {dbp}")
        data[name] = extract_ride_features(dbp, jid)

    per_ride = []
    ride_names = [r[0] for r in TRAINING_RIDES]
    for hold in ride_names:
        X_tr, y_tr, sw = _per_ride_balanced_weights([k for k in ride_names if k != hold], data)
        X_te = data[hold][0][data[hold][1] >= 0]
        y_te = data[hold][1][data[hold][1] >= 0]

        clf = GradientBoostingClassifier(
            n_estimators=40,
            max_depth=3,
            learning_rate=0.08,
            min_samples_leaf=25,
            subsample=0.8,
            random_state=42,
        )
        clf.fit(X_tr, y_tr, sample_weight=sw)
        prob = clf.predict_proba(X_te)[:, 1]
        pred = (prob >= 0.5).astype(int)
        per_ride.append({
            "ride": hold,
            "labeled_seconds": int(len(y_te)),
            "auc": round(float(roc_auc_score(y_te, prob)), 4),
            "f1": round(float(f1_score(y_te, pred)), 4),
            "accuracy": round(float(accuracy_score(y_te, pred)), 4),
            "precision": round(float(precision_score(y_te, pred)), 4),
            "recall": round(float(recall_score(y_te, pred)), 4),
        })

    loro_metrics = {
        "mean_auc": round(float(np.mean([r["auc"] for r in per_ride])), 4),
        "mean_f1": round(float(np.mean([r["f1"] for r in per_ride])), 4),
        "mean_accuracy": round(float(np.mean([r["accuracy"] for r in per_ride])), 4),
        "per_ride": per_ride,
    }

    # Final fit on all GPS-labeled rides with equal per-ride weighting
    X_all, y_all, sw_all = _per_ride_balanced_weights(ride_names, data)
    final_clf = GradientBoostingClassifier(
        n_estimators=40,
        max_depth=3,
        learning_rate=0.08,
        min_samples_leaf=25,
        subsample=0.8,
        random_state=42,
    )
    final_clf.fit(X_all, y_all, sample_weight=sw_all)
    payload = _export_gbdt_json(final_clf, loro_metrics)

    out_processed = REPO_ROOT / "data/processed/imu_stop_gbdt_v1.json"
    out_asset = REPO_ROOT / "android/app/src/main/assets/imu_stop_gbdt_v1.json"
    out_processed.parent.mkdir(parents=True, exist_ok=True)
    out_asset.parent.mkdir(parents=True, exist_ok=True)
    text = json.dumps(payload, separators=(",", ":"))
    out_processed.write_text(text + "\n", encoding="utf-8")
    out_asset.write_text(text + "\n", encoding="utf-8")

    # Feature importances & honest benchmark markdown report
    importances = sorted(zip(FEATURE_NAMES, final_clf.feature_importances_.tolist()), key=lambda x: -x[1])
    lines = [
        f"# On-Device IMU ML Stop Classifier Benchmark (`{MODEL_VERSION}`)",
        "",
        f"- **Trained:** `{payload['trained_at_utc']}`",
        f"- **Model:** `GradientBoostingClassifier(n_estimators=40, max_depth=3, lr=0.08)` exported as pure JSON (`{len(text)} bytes`, `{len(FEATURE_NAMES)}` features, per-ride equal-weight class balance)",
        f"- **Dataset:** `{len(y_all)}` clean GPS-labeled 1 s windows (`stop={(y_all == 1).sum()}`, `move={(y_all == 0).sum()}`) across {len(TRAINING_RIDES)} `SM-A326B` EWL rides (including `Dec12` with `EW3->EW1` pocket mode)",
        "",
        "## Leave-One-Ride-Out (LORO) Cross-Validation",
        "",
        "| Held-out Ride | Samples (s) | ROC-AUC | F1 | Accuracy | Precision | Recall |",
        "|---|---:|---:|---:|---:|---:|---:|",
    ]
    for r in per_ride:
        lines.append(
            f"| {r['ride']} | {r['labeled_seconds']} | {r['auc']:.4f} | {r['f1']:.4f} | "
            f"{r['accuracy']:.4f} | {r['precision']:.4f} | {r['recall']:.4f} |"
        )
    lines.extend([
        f"| **Mean** | — | **{loro_metrics['mean_auc']:.4f}** | **{loro_metrics['mean_f1']:.4f}** | **{loro_metrics['mean_accuracy']:.4f}** | — | — |",
        "",
        "## Top Feature Importances",
        "",
    ])
    for fname, imp in importances[:10]:
        lines.append(f"- `{fname}`: `{imp:.4f}`")
    lines.append("")
    (REPO_ROOT / "docs/IMU_ML_BENCHMARK.md").write_text("\n".join(lines), encoding="utf-8")

    print(f"[OK] Exported {MODEL_VERSION}: {len(text)} bytes, mean LORO AUC={loro_metrics['mean_auc']}, mean F1={loro_metrics['mean_f1']}")


if __name__ == "__main__":
    main()
