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
