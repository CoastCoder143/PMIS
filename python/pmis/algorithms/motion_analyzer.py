"""Experimental orientation-independent IMU motion state classifier.

Algorithm ID: motion_fsm_v0.1.0
Uses gravity removal + rotation-invariant 3D dynamic acceleration norm, walking-gait
spectral rejection (1.4-2.6 Hz), and finite-state segmentation to distinguish:
  - STATIONARY
  - TRANSITION_ACCEL_DECEL
  - CRUISING
  - HANDLING_OR_WALKING
"""

from __future__ import annotations

from dataclasses import dataclass
from typing import Any

import numpy as np

ALGORITHM_VERSION = "motion_fsm_v0.1.0"


@dataclass(frozen=True)
class MotionConfig:
    window_s: float = 2.0
    step_s: float = 1.0
    stationary_rms_max: float = 0.08
    transition_mean_dyn_min: float = 0.22
    walking_rms_min: float = 0.45
    walking_gait_ratio_min: float = 0.35
    min_stop_duration_s: float = 10.0


def _estimate_gravity_lpf(accel: np.ndarray, alpha: float = 0.92) -> np.ndarray:
    """First-order exponential low-pass gravity estimate (works regardless of phone orientation)."""
    grav = np.zeros_like(accel)
    grav[0] = accel[0]
    for i in range(1, len(accel)):
        grav[i] = alpha * grav[i - 1] + (1.0 - alpha) * accel[i]
    return grav


def analyze_motion_segments(motion_rows: list[dict[str, Any]], config: MotionConfig | None = None) -> dict[str, Any]:
    """Segment accelerometer observations into orientation-independent train/walking motion states."""
    cfg = config or MotionConfig()
    accel_rows = [r for r in motion_rows if r.get("sensor_type") in ("accelerometer", "linear_acceleration")]
    if len(accel_rows) < 25:
        return {
            "algorithm_version": ALGORITHM_VERSION,
            "states": [],
            "candidate_stops": [],
            "notes": "Insufficient accelerometer samples for motion segmentation.",
        }

    # Prefer raw accelerometer + gravity subtraction so both raw and rotated phones work uniformly
    raw_acc = [r for r in motion_rows if r.get("sensor_type") == "accelerometer"]
    use_linear = False
    if not raw_acc:
        raw_acc = accel_rows
        use_linear = True

    t_s = np.array([int(r["elapsed_realtime_ns"]) / 1e9 for r in raw_acc], dtype=float)
    t_s_rel = t_s - t_s[0]
    xyz = np.array([[float(r["x"]), float(r["y"]), float(r["z"])] for r in raw_acc], dtype=float)

    if use_linear:
        dyn_xyz = xyz
    else:
        grav = _estimate_gravity_lpf(xyz)
        dyn_xyz = xyz - grav

    dyn_mag = np.linalg.norm(dyn_xyz, axis=1)
    # Remove any slow residual offset within window via rolling centered mean difference later; keep raw norm
    dt_med = float(np.median(np.diff(t_s_rel))) if len(t_s_rel) > 1 else 0.02
    fs_hz = 1.0 / max(dt_med, 1e-4)

    states: list[dict[str, Any]] = []
    cur = 0.0
    total_dur = float(t_s_rel[-1])
    while cur + cfg.window_s <= total_dur + 1e-6:
        mask = (t_s_rel >= cur) & (t_s_rel < cur + cfg.window_s)
        seg_vec = dyn_xyz[mask]
        seg = dyn_mag[mask]
        if len(seg) >= 10:
            seg_ac = seg - np.mean(seg)
            rms_ac = float(np.sqrt(np.mean(seg_ac ** 2)))
            mean_dyn = float(np.mean(seg))

            # Spectral walking cadence check (1.4 - 2.6 Hz) on signed dominant axis
            # (avoiding norm rectification which doubles gait frequency from ~1.9 Hz to ~3.8 Hz)
            gait_ratio = 0.0
            if len(seg_vec) >= 16 and fs_hz >= 10.0:
                centered = seg_vec - np.mean(seg_vec, axis=0)
                _, _, vt = np.linalg.svd(centered, full_matrices=False)
                proj = centered @ vt[0]
                freqs = np.fft.rfftfreq(len(proj), d=1.0 / fs_hz)
                power = np.abs(np.fft.rfft(proj)) ** 2
                total_pow = float(np.sum(power[1:])) + 1e-9
                gait_pow = float(np.sum(power[(freqs >= 1.4) & (freqs <= 2.6)]))
                gait_ratio = gait_pow / total_pow

            if rms_ac >= cfg.walking_rms_min and gait_ratio >= cfg.walking_gait_ratio_min:
                label = "HANDLING_OR_WALKING"
            elif rms_ac <= cfg.stationary_rms_max and mean_dyn <= 0.14:
                label = "STATIONARY"
            elif mean_dyn >= cfg.transition_mean_dyn_min:
                label = "TRANSITION_ACCEL_DECEL"
            else:
                label = "CRUISING"

            states.append(
                {
                    "start_s": round(cur, 3),
                    "end_s": round(cur + cfg.window_s, 3),
                    "start_elapsed_ns": int(raw_acc[0]["elapsed_realtime_ns"] + cur * 1e9),
                    "end_elapsed_ns": int(raw_acc[0]["elapsed_realtime_ns"] + (cur + cfg.window_s) * 1e9),
                    "state": label,
                    "rms_ac": round(rms_ac, 4),
                    "mean_dyn": round(mean_dyn, 4),
                    "gait_ratio": round(gait_ratio, 4),
                }
            )
        cur += cfg.step_s

    # Merge contiguous STATIONARY intervals into candidate stops
    candidate_stops: list[dict[str, Any]] = []
    run_start: dict[str, Any] | None = None
    run_end: dict[str, Any] | None = None
    for st in states:
        if st["state"] == "STATIONARY":
            if run_start is None:
                run_start = st
            run_end = st
        else:
            if run_start is not None and run_end is not None:
                dur = (run_end["end_elapsed_ns"] - run_start["start_elapsed_ns"]) / 1e9
                if dur >= cfg.min_stop_duration_s:
                    candidate_stops.append(
                        {
                            "start_elapsed_ns": run_start["start_elapsed_ns"],
                            "end_elapsed_ns": run_end["end_elapsed_ns"],
                            "duration_s": round(dur, 2),
                        }
                    )
                run_start = None
                run_end = None
    if run_start is not None and run_end is not None:
        dur = (run_end["end_elapsed_ns"] - run_start["start_elapsed_ns"]) / 1e9
        if dur >= cfg.min_stop_duration_s:
            candidate_stops.append(
                {
                    "start_elapsed_ns": run_start["start_elapsed_ns"],
                    "end_elapsed_ns": run_end["end_elapsed_ns"],
                    "duration_s": round(dur, 2),
                }
            )

    return {
        "algorithm_version": ALGORITHM_VERSION,
        "estimated_fs_hz": round(fs_hz, 2),
        "states": states,
        "candidate_stops": candidate_stops,
    }


IMU_DWELL_ALGORITHM_VERSION = "imu_dwell_v2.3.0"


@dataclass(frozen=True)
class ImuDwellConfig:
    """Adaptive field-calibrated 50 Hz IMU stop/dwell detector config (mirrors Kotlin ImuStopDetector)."""
    baseline_window_s: int = 240
    warmup_s: int = 45
    min_contrast_mps2: float = 0.06
    enter_contrast_fraction: float = 0.35
    exit_contrast_fraction: float = 0.52
    min_floor_enter_mps2: float = 0.10
    max_cap_enter_mps2: float = 0.23
    min_hysteresis_gap_mps2: float = 0.025
    warmup_enter_mps2: float = 0.18
    warmup_exit_mps2: float = 0.22
    flat_enter_mps2: float = 0.16
    flat_exit_mps2: float = 0.20
    median_window_s: int = 5
    min_dwell_s: float = 10.0
    merge_gap_s: float = 30.0
    lpf_gravity_alpha: float = 0.92
    walking_accel_fallback_mps2: float = 1.15
    handling_gyro_threshold_rad_s: float = 0.35
    handling_max_mag_std_ut: float = 4.5
    max_handling_hold_s: int = 40
    mag_braking_block_std_ut: float = 5.0
    mag_departure_single_std_ut: float = 10.0
    mag_departure_sustained_std_ut: float = 6.5
    quiet_mag_max_std_ut: float = 2.5
    quiet_mag_exit_boost_mps2: float = 0.18
    max_quiet_vib_hold_s: int = 12


def _adaptive_thresholds(
    smooth: list[float],
    walking_flags: list[bool],
    handling_flags: list[bool],
    idx: int,
    cfg: ImuDwellConfig,
) -> tuple[float, float]:
    w_lo = max(0, idx - cfg.baseline_window_s + 1)
    win = sorted(smooth[k] for k in range(w_lo, idx + 1) if not walking_flags[k] and not handling_flags[k])
    n = len(win)
    if n < cfg.warmup_s:
        return cfg.warmup_enter_mps2, cfg.warmup_exit_mps2
    p15 = win[min(n - 1, int(n * 0.15))]
    p75 = win[min(n - 1, int(n * 0.75))]
    contrast = p75 - p15
    if contrast < cfg.min_contrast_mps2:
        return cfg.flat_enter_mps2, cfg.flat_exit_mps2
    enter_th = min(cfg.max_cap_enter_mps2, max(cfg.min_floor_enter_mps2, p15 + cfg.enter_contrast_fraction * contrast))
    raw_exit = p15 + cfg.exit_contrast_fraction * contrast
    exit_th = min(cfg.max_cap_enter_mps2 + 0.04, max(enter_th + cfg.min_hysteresis_gap_mps2, raw_exit))
    return enter_th, exit_th


def detect_imu_dwells(
    motion_rows: list[dict[str, Any]],
    config: ImuDwellConfig | None = None,
) -> dict[str, Any]:
    """Detect MRT station dwell windows from 50 Hz linear_acceleration (or LPF accelerometer).

    Mirrors Android Kotlin ImuStopDetector (imu_dwell_v2.2.0), calibrated across real SM-A326B rides.
    Excludes WALKING/TRANSFER and HANDLING seconds from the trailing 240 s adaptive baseline,
    holds stationary dwells across gyro phone-handling without traction surge, and uses
    magnetometer traction surges to block premature braking entry and pinpoint departures.
    """
    cfg = config or ImuDwellConfig()
    lin_rows = [r for r in motion_rows if r.get("sensor_type") == "linear_acceleration"]
    step_ns = sorted(int(r["elapsed_realtime_ns"]) for r in motion_rows if r.get("sensor_type") == "step_detector")
    use_linear = bool(lin_rows)
    src = lin_rows if use_linear else [r for r in motion_rows if r.get("sensor_type") == "accelerometer"]
    if len(src) < 25:
        return {
            "algorithm_version": IMU_DWELL_ALGORITHM_VERSION,
            "sensor_used": "linear_acceleration" if use_linear else "accelerometer",
            "dwells": [],
            "events": [],
        }

    src = sorted(src, key=lambda r: int(r["elapsed_realtime_ns"]))
    xyz = np.array([[float(r["x"]), float(r["y"]), float(r["z"])] for r in src], dtype=float)
    dyn_xyz = xyz if use_linear else (xyz - _estimate_gravity_lpf(xyz, alpha=cfg.lpf_gravity_alpha))
    mags = np.linalg.norm(dyn_xyz, axis=1)

    origin_ns = int(src[0]["elapsed_realtime_ns"])
    gyro_by_sec: dict[int, list[float]] = {}
    mag_by_sec: dict[int, list[float]] = {}
    for r in motion_rows:
        st = r.get("sensor_type")
        if st not in ("gyroscope", "magnetometer"):
            continue
        sec = (int(r["elapsed_realtime_ns"]) - origin_ns) // 1_000_000_000
        if sec < 0:
            continue
        val_m = float(np.sqrt(float(r["x"]) ** 2 + float(r["y"]) ** 2 + float(r["z"]) ** 2))
        if st == "gyroscope":
            gyro_by_sec.setdefault(sec, []).append(val_m)
        else:
            mag_by_sec.setdefault(sec, []).append(val_m)
    buckets: list[dict[str, Any]] = []
    cur_sec: int | None = None
    cur_start_u = 0
    cur_start_e = 0
    cur_end_u = 0
    cur_end_e = 0
    cur_sum = 0.0
    cur_cnt = 0

    for row, mag in zip(src, mags):
        e_ns = int(row["elapsed_realtime_ns"])
        u_ms = int(row["utc_epoch_ms"])
        sec = (e_ns - origin_ns) // 1_000_000_000
        if cur_sec is None:
            cur_sec = sec
            cur_start_u = cur_end_u = u_ms
            cur_start_e = cur_end_e = e_ns
            cur_sum = float(mag)
            cur_cnt = 1
        elif sec == cur_sec:
            cur_end_u = u_ms
            cur_end_e = e_ns
            cur_sum += float(mag)
            cur_cnt += 1
        elif sec > cur_sec:
            g_list = gyro_by_sec.get(cur_sec)
            m_list = mag_by_sec.get(cur_sec)
            buckets.append({
                "sec": cur_sec,
                "start_utc_ms": cur_start_u,
                "start_elapsed_ns": cur_start_e,
                "end_utc_ms": cur_end_u,
                "end_elapsed_ns": cur_end_e,
                "mean_mag": cur_sum / cur_cnt,
                "gyro_mean": float(sum(g_list) / len(g_list)) if g_list else 0.0,
                "mag_std": float(np.std(m_list)) if m_list and len(m_list) > 2 else 0.0,
            })
            cur_sec = sec
            cur_start_u = cur_end_u = u_ms
            cur_start_e = cur_end_e = e_ns
            cur_sum = float(mag)
            cur_cnt = 1
    if cur_sec is not None and cur_cnt > 0:
        g_list = gyro_by_sec.get(cur_sec)
        m_list = mag_by_sec.get(cur_sec)
        buckets.append({
            "sec": cur_sec,
            "start_utc_ms": cur_start_u,
            "start_elapsed_ns": cur_start_e,
            "end_utc_ms": cur_end_u,
            "end_elapsed_ns": cur_end_e,
            "mean_mag": cur_sum / cur_cnt,
            "gyro_mean": float(sum(g_list) / len(g_list)) if g_list else 0.0,
            "mag_std": float(np.std(m_list)) if m_list and len(m_list) > 2 else 0.0,
        })

    half = cfg.median_window_s // 2
    smooth: list[float] = []
    walking_flags: list[bool] = []
    handling_flags: list[bool] = []
    step_ptr = 0
    for i in range(len(buckets)):
        lo = max(0, i - half)
        hi = min(len(buckets), i + half + 1)
        vals = sorted(buckets[k]["mean_mag"] for k in range(lo, hi))
        smooth.append(vals[len(vals) // 2])

        end_ns = buckets[i]["end_elapsed_ns"]
        while step_ptr < len(step_ns) and step_ns[step_ptr] < end_ns - 5_000_000_000:
            step_ptr += 1
        steps_in_win = 0
        k_ptr = step_ptr
        while k_ptr < len(step_ns) and step_ns[k_ptr] <= end_ns:
            steps_in_win += 1
            k_ptr += 1
        g_mean = buckets[i]["gyro_mean"]
        m_std = buckets[i]["mag_std"]
        is_walk = steps_in_win >= 2 or (
            buckets[i]["mean_mag"] >= cfg.walking_accel_fallback_mps2
            and g_mean < cfg.handling_gyro_threshold_rad_s
        )
        is_hand = (not is_walk) and g_mean >= cfg.handling_gyro_threshold_rad_s and m_std < cfg.handling_max_mag_std_ut
        walking_flags.append(is_walk)
        handling_flags.append(is_hand)

    has_seen_mag = bool(mag_by_sec)
    raw_dwells: list[tuple[int, int]] = []
    in_dwell = False
    d_start = 0
    h_streak = 0
    q_streak = 0
    mag_hi_streak = 0
    for i, val in enumerate(smooth):
        enter_th, exit_th = _adaptive_thresholds(smooth, walking_flags, handling_flags, i, cfg)
        walking_now = walking_flags[i]
        handling_now = handling_flags[i]
        ms = buckets[i]["mag_std"]
        if ms >= cfg.mag_departure_sustained_std_ut and not handling_now:
            mag_hi_streak += 1
        else:
            mag_hi_streak = 0
        mag_surge_dep = (ms >= cfg.mag_departure_single_std_ut and not handling_now) or mag_hi_streak >= 2
        mag_active_braking = ms >= cfg.mag_braking_block_std_ut

        if not in_dwell:
            if not walking_now and not handling_now and not mag_active_braking and val <= enter_th:
                in_dwell = True
                d_start = i
                h_streak = 0
                q_streak = 0
        else:
            dur_so_far = (buckets[i]["end_elapsed_ns"] - buckets[d_start]["start_elapsed_ns"]) / 1e9
            if handling_now:
                h_streak += 1
            else:
                h_streak = 0
            quiet_vib = (
                has_seen_mag
                and not handling_now
                and ms < cfg.quiet_mag_max_std_ut
                and val <= exit_th + cfg.quiet_mag_exit_boost_mps2
            )
            if quiet_vib and val > exit_th:
                q_streak += 1
            else:
                q_streak = 0
            accel_exit = (
                val > exit_th
                and (not handling_now or h_streak > cfg.max_handling_hold_s)
                and (not quiet_vib or q_streak > cfg.max_quiet_vib_hold_s)
            )
            should_exit = (
                walking_now
                or (dur_so_far >= cfg.min_dwell_s and mag_surge_dep)
                or accel_exit
            )
            if should_exit:
                end_i = i - 1
                if end_i >= d_start:
                    dur_s = (buckets[end_i]["end_elapsed_ns"] - buckets[d_start]["start_elapsed_ns"]) / 1e9
                    if dur_s >= cfg.min_dwell_s:
                        raw_dwells.append((d_start, end_i))
                in_dwell = False
                h_streak = 0
                q_streak = 0
    if in_dwell and buckets:
        end_i = len(buckets) - 1
        dur_s = (buckets[end_i]["end_elapsed_ns"] - buckets[d_start]["start_elapsed_ns"]) / 1e9
        if dur_s >= cfg.min_dwell_s:
            raw_dwells.append((d_start, end_i))

    merged: list[tuple[int, int]] = []
    for s_i, e_i in raw_dwells:
        if merged and (buckets[s_i]["sec"] - buckets[merged[-1][1]]["sec"]) < cfg.merge_gap_s:
            merged[-1] = (merged[-1][0], e_i)
        else:
            merged.append((s_i, e_i))

    dwells: list[dict[str, Any]] = []
    events: list[dict[str, Any]] = []
    for idx, (s_i, e_i) in enumerate(merged, start=1):
        first = buckets[s_i]
        last = buckets[e_i]
        dur_s = round((last["end_elapsed_ns"] - first["start_elapsed_ns"]) / 1e9, 2)
        mean_a = round(sum(buckets[k]["mean_mag"] for k in range(s_i, e_i + 1)) / (e_i - s_i + 1), 3)
        dwell_rec = {
            "stop_index": idx,
            "start_utc_ms": first["start_utc_ms"],
            "start_elapsed_ns": first["start_elapsed_ns"],
            "end_utc_ms": last["end_utc_ms"],
            "end_elapsed_ns": last["end_elapsed_ns"],
            "dwell_s": dur_s,
            "mean_linear_accel_mps2": mean_a,
        }
        dwells.append(dwell_rec)
        ev_common = {
            "station_id": None,
            "timestamp_uncertainty_s": 2.0,
            "detection_method": "imu_adaptive_linear_accel_hysteresis",
            "supporting_evidence": {
                "dwell_s": dur_s,
                "mean_linear_accel_mps2": mean_a,
                "stop_index": idx,
            },
            "confidence_level": "probable",
            "confidence_score": 0.70,
            "gps_available": False,
        }
        events.append({
            **ev_common,
            "event_type": "imu_stop_arrival",
            "event_utc_ms": first["start_utc_ms"],
            "event_elapsed_ns": first["start_elapsed_ns"],
        })
        events.append({
            **ev_common,
            "event_type": "imu_stop_departure",
            "event_utc_ms": last["end_utc_ms"],
            "event_elapsed_ns": last["end_elapsed_ns"],
        })

    return {
        "algorithm_version": IMU_DWELL_ALGORITHM_VERSION,
        "sensor_used": "linear_acceleration" if use_linear else "accelerometer",
        "dwells": dwells,
        "events": events,
    }


def fuse_gps_and_imu_dwells(
    gps_events: list[dict[str, Any]],
    imu_dwells: list[dict[str, Any]],
) -> list[dict[str, Any]]:
    """Fuse GPS station events with IMU dwells to recover departures and blackout stations.

    - If a GPS station has `station_arrival` without `station_departure` and an IMU dwell
      overlaps that arrival, recovers `station_departure` from the IMU dwell end.
    - If `missing_station` events span a GPS blackout between two GPS stations and the number
      of unmatched IMU dwells inside that time window equals the missing station count,
      maps each IMU dwell in chronological order onto the missing stations (confidence='probable').
    """
    fused = list(gps_events)
    used_dwell_indices: set[int] = set()

    arrivals_by_stn = {e["station_id"]: e for e in gps_events if e["event_type"] == "station_arrival" and e.get("station_id")}
    departures_by_stn = {e["station_id"]: e for e in gps_events if e["event_type"] == "station_departure" and e.get("station_id")}

    # 1. Recover missing GPS departures via overlapping IMU dwells
    for sid, arr in arrivals_by_stn.items():
        arr_ns = int(arr["event_elapsed_ns"])
        for idx, dw in enumerate(imu_dwells):
            if dw["start_elapsed_ns"] - 15_000_000_000 <= arr_ns <= dw["end_elapsed_ns"] + 15_000_000_000:
                used_dwell_indices.add(idx)
                if sid not in departures_by_stn:
                    fused.append({
                        "station_id": sid,
                        "event_type": "station_departure",
                        "event_utc_ms": dw["end_utc_ms"],
                        "event_elapsed_ns": dw["end_elapsed_ns"],
                        "timestamp_uncertainty_s": 2.0,
                        "detection_method": "imu_dwell_departure_recovery",
                        "supporting_evidence": {
                            "dwell_s": dw["dwell_s"],
                            "mean_linear_accel_mps2": dw["mean_linear_accel_mps2"],
                        },
                        "confidence_level": "probable",
                        "confidence_score": 0.72,
                        "gps_available": False,
                    })
                    departures_by_stn[sid] = fused[-1]
                break

    # 2. Map unmatched IMU dwells onto missing_station topology gaps
    missing_groups: dict[tuple[str, str], list[dict[str, Any]]] = {}
    for e in gps_events:
        if e["event_type"] == "missing_station":
            ev = e.get("supporting_evidence") or {}
            key = (str(ev.get("from_station", "")), str(ev.get("to_station", "")))
            missing_groups.setdefault(key, []).append(e)

    for (from_sid, to_sid), miss_list in missing_groups.items():
        win_start_ns = int(departures_by_stn[from_sid]["event_elapsed_ns"]) if from_sid in departures_by_stn else (
            int(arrivals_by_stn[from_sid]["event_elapsed_ns"]) if from_sid in arrivals_by_stn else 0
        )
        win_end_ns = int(arrivals_by_stn[to_sid]["event_elapsed_ns"]) if to_sid in arrivals_by_stn else int(miss_list[0]["event_elapsed_ns"])
        in_gap = [
            (idx, dw)
            for idx, dw in enumerate(imu_dwells)
            if idx not in used_dwell_indices and win_start_ns < dw["start_elapsed_ns"] < win_end_ns
        ]
        if len(in_gap) == len(miss_list):
            for miss_ev, (idx, dw) in zip(miss_list, in_gap):
                used_dwell_indices.add(idx)
                sid = miss_ev["station_id"]
                ev_meta = {
                    "dwell_s": dw["dwell_s"],
                    "mean_linear_accel_mps2": dw["mean_linear_accel_mps2"],
                    "from_station": from_sid,
                    "to_station": to_sid,
                }
                fused.append({
                    "station_id": sid,
                    "event_type": "station_arrival",
                    "event_utc_ms": dw["start_utc_ms"],
                    "event_elapsed_ns": dw["start_elapsed_ns"],
                    "timestamp_uncertainty_s": 2.0,
                    "detection_method": "imu_topology_gap_fusion",
                    "supporting_evidence": ev_meta,
                    "confidence_level": "probable",
                    "confidence_score": 0.70,
                    "gps_available": False,
                })
                fused.append({
                    "station_id": sid,
                    "event_type": "station_departure",
                    "event_utc_ms": dw["end_utc_ms"],
                    "event_elapsed_ns": dw["end_elapsed_ns"],
                    "timestamp_uncertainty_s": 2.0,
                    "detection_method": "imu_topology_gap_fusion",
                    "supporting_evidence": ev_meta,
                    "confidence_level": "probable",
                    "confidence_score": 0.70,
                    "gps_available": False,
                })

    fused.sort(key=lambda e: int(e["event_elapsed_ns"]))
    return fused
