"""Pure-Python inference for the trained on-device GBDT IMU stop classifier.

Algorithm ID: imu_ml_gbdt_v1.0.0
Zero external ML dependencies required at inference time (runs cleanly in PC Python or Android Termux).
"""

from __future__ import annotations

import json
import math
from dataclasses import dataclass
from pathlib import Path
from typing import Any

IMU_ML_ALGORITHM_VERSION = "imu_ml_gbdt_v1.1.0"


def _median(vals: list[float]) -> float:
    s = sorted(vals)
    n = len(s)
    mid = n // 2
    if n % 2 == 1:
        return s[mid]
    return 0.5 * (s[mid - 1] + s[mid])


def _percentile(sorted_vals: list[float], q: float) -> float:
    n = len(sorted_vals)
    if n == 0:
        return 0.0
    if n == 1:
        return sorted_vals[0]
    pos = q * (n - 1)
    lo = int(math.floor(pos))
    hi = int(math.ceil(pos))
    if lo == hi:
        return sorted_vals[lo]
    frac = pos - lo
    return sorted_vals[lo] * (1.0 - frac) + sorted_vals[hi] * frac


def _std_pop(vals: list[float]) -> float:
    n = len(vals)
    if n <= 1:
        return 0.0
    mean = sum(vals) / n
    var = sum((v - mean) ** 2 for v in vals) / n
    return math.sqrt(max(0.0, var))


@dataclass(frozen=True)
class _Tree:
    feature: list[int]
    threshold: list[float]
    left: list[int]
    right: list[int]
    value: list[float]

    def predict(self, feat: list[float]) -> float:
        node = 0
        while True:
            f_idx = self.feature[node]
            if f_idx < 0:
                return self.value[node]
            if feat[f_idx] <= self.threshold[node]:
                node = self.left[node]
            else:
                node = self.right[node]


class ImuStopGbdtModel:
    """Pure-Python evaluator for exported sklearn binary GradientBoostingClassifier."""

    def __init__(
        self,
        model_version: str,
        feature_names: list[str],
        init_logit: float,
        learning_rate: float,
        enter_prob: float,
        exit_prob: float,
        min_dwell_s: int,
        merge_gap_s: int,
        trees: list[_Tree],
    ) -> None:
        self.model_version = model_version
        self.feature_names = feature_names
        self.init_logit = init_logit
        self.learning_rate = learning_rate
        self.enter_prob = enter_prob
        self.exit_prob = exit_prob
        self.min_dwell_s = min_dwell_s
        self.merge_gap_s = merge_gap_s
        self._trees = trees

    @classmethod
    def from_dict(cls, payload: dict[str, Any]) -> "ImuStopGbdtModel":
        trees = [
            _Tree(
                feature=[int(x) for x in t["feature"]],
                threshold=[float(x) for x in t["threshold"]],
                left=[int(x) for x in t["left"]],
                right=[int(x) for x in t["right"]],
                value=[float(x) for x in t["value"]],
            )
            for t in payload["trees"]
        ]
        return cls(
            model_version=str(payload.get("model_version", IMU_ML_ALGORITHM_VERSION)),
            feature_names=[str(x) for x in payload["feature_names"]],
            init_logit=float(payload["init_logit"]),
            learning_rate=float(payload["learning_rate"]),
            enter_prob=float(payload.get("enter_prob", 0.58)),
            exit_prob=float(payload.get("exit_prob", 0.38)),
            min_dwell_s=int(payload.get("min_dwell_s", 10)),
            merge_gap_s=int(payload.get("merge_gap_s", 28)),
            trees=trees,
        )

    @classmethod
    def from_json(cls, path: str | Path) -> "ImuStopGbdtModel":
        payload = json.loads(Path(path).read_text(encoding="utf-8"))
        return cls.from_dict(payload)

    def predict_proba(self, features: list[float]) -> float:
        logit = self.init_logit
        lr = self.learning_rate
        for tree in self._trees:
            logit += lr * tree.predict(features)
        if logit >= 0.0:
            z = math.exp(-logit)
            return 1.0 / (1.0 + z)
        z = math.exp(logit)
        return z / (1.0 + z)


def _estimate_gravity_lpf(vecs: list[tuple[float, float, float]], alpha: float = 0.92) -> list[tuple[float, float, float]]:
    if not vecs:
        return []
    gx, gy, gz = vecs[0]
    out = [(0.0, 0.0, 0.0)]
    for ax, ay, az in vecs[1:]:
        gx = alpha * gx + (1.0 - alpha) * ax
        gy = alpha * gy + (1.0 - alpha) * ay
        gz = alpha * gz + (1.0 - alpha) * az
        out.append((ax - gx, ay - gy, az - gz))
    return out


def detect_imu_dwells_ml(
    motion_rows: list[dict[str, Any]],
    model: ImuStopGbdtModel,
    reset_elapsed_ns: list[int] | None = None,
) -> dict[str, Any]:
    """Run causal ML GBDT stop detection over recorded motion_observations rows."""
    lin_rows = [r for r in motion_rows if r.get("sensor_type") == "linear_acceleration"]
    use_linear = bool(lin_rows)
    src = lin_rows if use_linear else [r for r in motion_rows if r.get("sensor_type") == "accelerometer"]
    if len(src) < 25:
        return {
            "algorithm_version": model.model_version,
            "sensor_used": "linear_acceleration" if use_linear else "accelerometer",
            "dwells": [],
            "events": [],
        }

    src = sorted(src, key=lambda r: int(r["elapsed_realtime_ns"]))
    origin_ns = int(src[0]["elapsed_realtime_ns"])
    step_ns = sorted(int(r["elapsed_realtime_ns"]) for r in motion_rows if r.get("sensor_type") == "step_detector")

    vecs = [(float(r["x"]), float(r["y"]), float(r["z"])) for r in src]
    if not use_linear:
        vecs = _estimate_gravity_lpf(vecs)

    l_by: dict[int, list[float]] = {}
    sec_bounds: dict[int, tuple[int, int, int, int]] = {}
    for row, (dx, dy, dz) in zip(src, vecs):
        e_ns = int(row["elapsed_realtime_ns"])
        u_ms = int(row["utc_epoch_ms"])
        sec = (e_ns - origin_ns) // 1_000_000_000
        if sec < 0:
            continue
        mag = math.sqrt(dx * dx + dy * dy + dz * dz)
        l_by.setdefault(sec, []).append(mag)
        if sec not in sec_bounds:
            sec_bounds[sec] = (u_ms, e_ns, u_ms, e_ns)
        else:
            su, se, _, _ = sec_bounds[sec]
            sec_bounds[sec] = (su, se, u_ms, e_ns)

    g_by: dict[int, list[float]] = {}
    m_by: dict[int, list[float]] = {}
    mxyz_by: dict[int, list[tuple[float, float, float]]] = {}
    for r in motion_rows:
        st = r.get("sensor_type")
        if st not in ("gyroscope", "magnetometer"):
            continue
        sec = (int(r["elapsed_realtime_ns"]) - origin_ns) // 1_000_000_000
        if sec < 0:
            continue
        fx, fy, fz = float(r["x"]), float(r["y"]), float(r["z"])
        val_m = math.sqrt(fx * fx + fy * fy + fz * fz)
        if st == "gyroscope":
            g_by.setdefault(sec, []).append(val_m)
        else:
            m_by.setdefault(sec, []).append(val_m)
            mxyz_by.setdefault(sec, []).append((fx, fy, fz))

    secs = sorted(l_by.keys())
    raw_lmean: list[float] = []
    raw_lstd: list[float] = []
    raw_mmean: list[float] = []
    raw_mstd: list[float] = []
    raw_mvstd: list[float] = []
    raw_mdelta: list[float] = []
    raw_gyro: list[float] = []
    hist_med5: list[float] = []
    nw_meds: list[float] = []
    nw_stds: list[float] = []
    nw_mstds: list[float] = []
    nw_mvstds: list[float] = []

    probs: list[float] = []
    walking_flags: list[bool] = []
    handling_flags: list[bool] = []
    buckets_meta: list[tuple[int, int, int, int, int, float]] = []
    sp = 0
    walk_streak_sec = 0
    last_walk_sec = -999
    pending_resets = sorted(int(ns) for ns in (reset_elapsed_ns or []))
    reset_ptr = 0

    for idx, sec in enumerate(secs):
        lv = l_by[sec]
        gv = g_by.get(sec, [0.0])
        mv = m_by.get(sec, [45.0])
        mxyz = mxyz_by.get(sec, [])
        su, se, eu, ee = sec_bounds[sec]
        lm = sum(lv) / len(lv)
        ls = _std_pop(lv)
        gm = sum(gv) / len(gv)
        mm = sum(mv) / len(mv)
        ms = _std_pop(mv) if len(mv) > 2 else 0.0
        if len(mxyz) > 2:
            sx = _std_pop([p[0] for p in mxyz])
            sy = _std_pop([p[1] for p in mxyz])
            sz = _std_pop([p[2] for p in mxyz])
            mvs = math.sqrt(sx * sx + sy * sy + sz * sz)
        else:
            mvs = 0.0

        while sp < len(step_ns) and step_ns[sp] < ee - 5_000_000_000:
            sp += 1
        st5 = 0
        kp = sp
        while kp < len(step_ns) and step_ns[kp] <= ee:
            st5 += 1
            kp += 1

        explicit_reset = False
        while reset_ptr < len(pending_resets) and pending_resets[reset_ptr] <= ee:
            explicit_reset = True
            reset_ptr += 1

        if st5 >= 2:
            if sec - last_walk_sec > 30:
                walk_streak_sec = 0
            walk_streak_sec += 1
            last_walk_sec = sec
        elif walk_streak_sec >= 25 and 1 <= (sec - last_walk_sec) <= 3:
            explicit_reset = True
            walk_streak_sec = 0

        if explicit_reset:
            nw_meds.clear()
            nw_stds.clear()
            nw_mstds.clear()
            nw_mvstds.clear()
            hist_med5.clear()

        raw_lmean.append(lm)
        raw_lstd.append(ls)
        raw_mmean.append(mm)
        raw_mstd.append(ms)
        raw_mvstd.append(mvs)
        raw_mdelta.append(abs(mm - raw_mmean[-2]) if len(raw_mmean) >= 2 else 0.0)
        raw_gyro.append(gm)

        lm5 = _median(raw_lmean[max(0, idx - 4) : idx + 1])
        lm11 = _median(raw_lmean[max(0, idx - 10) : idx + 1])
        ls5 = _median(raw_lstd[max(0, idx - 4) : idx + 1])
        lmin5 = min(raw_lmean[max(0, idx - 4) : idx + 1])
        gm5 = _median(raw_gyro[max(0, idx - 4) : idx + 1])
        ms5 = _median(raw_mstd[max(0, idx - 4) : idx + 1])
        msmax5 = max(raw_mstd[max(0, idx - 4) : idx + 1])
        mvs5 = _median(raw_mvstd[max(0, idx - 4) : idx + 1])
        mvsmax5 = max(raw_mvstd[max(0, idx - 4) : idx + 1])
        deltas = [abs(raw_mmean[k] - raw_mmean[k - 1]) for k in range(max(1, idx - 4), idx + 1)]
        md5 = max(deltas) if deltas else 0.0
        mdmed5 = _median(deltas) if deltas else 0.0

        is_walk = (st5 >= 2) or (lm >= 1.15 and gm < 0.35)
        is_hand = (not is_walk) and gm >= 0.35 and ms < 4.5
        if not is_walk and not is_hand:
            nw_meds.append(lm5)
            nw_stds.append(ls5)
            nw_mstds.append(ms5)
            nw_mvstds.append(mvs5)

        w240 = sorted(nw_meds[-240:])
        if len(w240) >= 30:
            p15 = _percentile(w240, 0.15)
            p75 = _percentile(w240, 0.75)
            sp75 = _percentile(sorted(nw_stds[-240:]), 0.75)
            mp75 = _percentile(sorted(nw_mstds[-240:]), 0.75)
            mvp75 = _percentile(sorted(nw_mvstds[-240:]), 0.75)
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
        probs.append(model.predict_proba(feat))
        walking_flags.append(is_walk)
        handling_flags.append(is_hand)
        buckets_meta.append((sec, su, se, eu, ee, lm))

    sm_probs = [
        _median(probs[max(0, i - 2) : min(len(probs), i + 3)])
        for i in range(len(probs))
    ]

    raw_dwells: list[tuple[int, int]] = []
    in_dwell = False
    d_start = 0
    handling_hold = 0
    for i, p in enumerate(sm_probs):
        if not in_dwell:
            if not walking_flags[i] and p >= model.enter_prob:
                in_dwell = True
                d_start = i
                handling_hold = 0
        else:
            lo5 = max(0, i - 4)
            recent_handling = any(handling_flags[lo5 : i + 1]) or _median(raw_gyro[lo5 : i + 1]) >= 0.22
            motor_idle = raw_mstd[i] < 3.5 and _median(raw_mstd[lo5 : i + 1]) < 2.8
            if not walking_flags[i] and p < model.exit_prob and recent_handling and motor_idle and handling_hold < 12:
                handling_hold += 1
                continue
            handling_hold = 0
            if walking_flags[i] or p < model.exit_prob:
                end_i = i - 1
                if end_i >= d_start:
                    dur_s = (buckets_meta[end_i][4] - buckets_meta[d_start][2]) / 1e9
                    if dur_s >= model.min_dwell_s:
                        raw_dwells.append((d_start, end_i))
                in_dwell = False
    if in_dwell and buckets_meta:
        end_i = len(buckets_meta) - 1
        dur_s = (buckets_meta[end_i][4] - buckets_meta[d_start][2]) / 1e9
        if dur_s >= model.min_dwell_s:
            raw_dwells.append((d_start, end_i))

    merged: list[tuple[int, int]] = []
    for s_i, e_i in raw_dwells:
        if merged and (buckets_meta[s_i][0] - buckets_meta[merged[-1][1]][0]) < model.merge_gap_s:
            merged[-1] = (merged[-1][0], e_i)
        else:
            merged.append((s_i, e_i))

    dwells: list[dict[str, Any]] = []
    events: list[dict[str, Any]] = []
    for idx, (s_i, e_i) in enumerate(merged, start=1):
        # Onset/offset edge snapping: advance past smooth braking/coasting into first 3 s settled
        # stop window, and trim trailing magnetic traction launch seconds.
        max_s = min(e_i - model.min_dwell_s, s_i + 24)
        for k in range(s_i, max_s + 1):
            w_end = min(e_i, k + 2)
            w_len = w_end - k + 1
            has_brake = any(
                raw_mstd[j] >= 3.2 or raw_mvstd[j] >= 6.0 or raw_mdelta[j] >= 7.5
                for j in range(k, w_end + 1)
            )
            mean_dm = sum(raw_mdelta[j] for j in range(k, w_end + 1)) / w_len
            if probs[k] >= 0.65 and not has_brake and mean_dm < 4.5 and raw_lmean[k] < 0.24:
                s_i = k
                break
        min_e = max(s_i + model.min_dwell_s, e_i - 12)
        while e_i > min_e:
            mag_launch = raw_mstd[e_i] >= 3.2 or raw_mvstd[e_i] >= 6.0 or raw_mdelta[e_i] >= 7.5
            if probs[e_i] < 0.72 and (mag_launch or raw_lmean[e_i] >= 0.24):
                e_i -= 1
            else:
                break

        first = buckets_meta[s_i]
        last = buckets_meta[e_i]
        dur_s = round((last[4] - first[2]) / 1e9, 2)
        mean_a = round(sum(buckets_meta[k][5] for k in range(s_i, e_i + 1)) / (e_i - s_i + 1), 3)
        mean_p = round(sum(sm_probs[k] for k in range(s_i, e_i + 1)) / (e_i - s_i + 1), 3)
        dwells.append({
            "stop_index": idx,
            "start_utc_ms": first[1],
            "start_elapsed_ns": first[2],
            "end_utc_ms": last[3],
            "end_elapsed_ns": last[4],
            "dwell_s": dur_s,
            "mean_linear_accel_mps2": mean_a,
            "mean_stop_probability": mean_p,
        })
        ev_common = {
            "station_id": None,
            "timestamp_uncertainty_s": 2.0,
            "detection_method": "imu_ml_gbdt_hysteresis",
            "supporting_evidence": {
                "dwell_s": dur_s,
                "mean_linear_accel_mps2": mean_a,
                "mean_stop_probability": mean_p,
                "stop_index": idx,
            },
            "confidence_level": "high" if mean_p >= 0.72 else "probable",
            "confidence_score": mean_p,
            "gps_available": False,
        }
        events.append({
            **ev_common,
            "event_type": "imu_stop_arrival",
            "event_utc_ms": first[1],
            "event_elapsed_ns": first[2],
        })
        events.append({
            **ev_common,
            "event_type": "imu_stop_departure",
            "event_utc_ms": last[3],
            "event_elapsed_ns": last[4],
        })

    return {
        "algorithm_version": model.model_version,
        "sensor_used": "linear_acceleration" if use_linear else "accelerometer",
        "dwells": dwells,
        "events": events,
        "probabilities": probs,
    }
