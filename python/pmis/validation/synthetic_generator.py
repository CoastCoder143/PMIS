"""Synthetic MRT journey generator covering all 14 Section 20.2 test scenarios.

All outputs are explicitly tagged `is_synthetic=True` and NEVER represent real observations.
"""

from __future__ import annotations

import json
import math
from pathlib import Path
from typing import Any

import numpy as np

from pmis.mrt.network import MrtNetwork, geodesic_m

BASE_UTC_MS = 1764720000000  # 2025-12-03T00:00:00Z
BASE_ELAPSED_NS = 10_000_000_000  # 10s monotonic offset


def _simulate_rail_trajectory(
    network: MrtNetwork,
    station_ids: list[str],
    dwell_s: float = 24.0,
    cruise_mps: float = 20.0,
    unexpected_stop: tuple[int, float] | None = None,
    accel_hz: int = 25,
    rotate_phone: bool = False,
    seed: int = 42,
) -> dict[str, Any]:
    """Generate deterministic 1 Hz GNSS + 25 Hz IMU trajectory along real station coordinates."""
    rng = np.random.default_rng(seed)
    stations = [network.stations[sid] for sid in station_ids]

    t_s = 0.0
    locations: list[dict[str, Any]] = []
    motions: list[dict[str, Any]] = []
    ground_truth: list[dict[str, Any]] = []

    def _rot_matrix(theta: float) -> np.ndarray:
        c, s = math.cos(theta), math.sin(theta)
        return np.array([[c, -s, 0.0], [s, c, 0.0], [0.0, 0.0, 1.0]])

    def _emit_motion_step(t_now: float, fwd_acc: float, cruising: bool) -> None:
        theta = 0.35 + (0.04 * t_now if rotate_phone else 0.0)
        rot = _rot_matrix(theta)
        # Body gravity vector rotated with phone
        grav = rot @ np.array([0.8, 1.2, 9.7])
        n_sub = max(1, accel_hz)
        for k in range(n_sub):
            tk = t_now + k / accel_hz
            vib = rng.normal(0.0, 0.08 if cruising else 0.015, size=3)
            dyn = rot @ np.array([fwd_acc, 0.0, 0.0]) + vib
            acc = grav + dyn
            motions.append(
                {
                    "sensor_type": "accelerometer",
                    "utc_epoch_ms": BASE_UTC_MS + int(round(tk * 1000)),
                    "elapsed_realtime_ns": BASE_ELAPSED_NS + int(round(tk * 1e9)),
                    "x": round(float(acc[0]), 5),
                    "y": round(float(acc[1]), 5),
                    "z": round(float(acc[2]), 5),
                }
            )

    def _emit_loc(t_now: float, lat: float, lon: float, spd: float, acc_m: float = 8.0) -> None:
        locations.append(
            {
                "obs_id": len(locations) + 1,
                "utc_epoch_ms": BASE_UTC_MS + int(round(t_now * 1000)),
                "elapsed_realtime_ns": BASE_ELAPSED_NS + int(round(t_now * 1e9)),
                "fix_elapsed_ns": BASE_ELAPSED_NS + int(round(t_now * 1e9)),
                "fix_age_s": 0.2,
                "latitude": round(lat, 7),
                "longitude": round(lon, 7),
                "accuracy_m": acc_m,
                "speed_mps": round(spd, 3),
                "provider": "gps_synthetic",
                "is_fresh": True,
                "is_gnss_available": True,
            }
        )

    for idx, stn in enumerate(stations):
        arr_t = t_s
        for _ in range(int(dwell_s)):
            _emit_loc(t_s, stn.latitude, stn.longitude, 0.0)
            _emit_motion_step(t_s, 0.0, cruising=False)
            t_s += 1.0
        dep_t = t_s
        ground_truth.append(
            {
                "station_id": stn.station_id,
                "arrival_s": arr_t,
                "passage_s": (arr_t + dep_t) / 2.0,
                "departure_s": dep_t,
            }
        )

        if idx == len(stations) - 1:
            break

        nxt = stations[idx + 1]
        dist_m = geodesic_m(stn.latitude, stn.longitude, nxt.latitude, nxt.longitude)
        # Trapezoidal profile: 10s accel, cruise, 10s decel
        a_dur = 10.0
        d_dur = 10.0
        a_dist = 0.5 * cruise_mps * a_dur
        d_dist = 0.5 * cruise_mps * d_dur
        c_dist = max(0.0, dist_m - a_dist - d_dist)
        c_dur = c_dist / cruise_mps
        seg_dur = a_dur + c_dur + d_dur

        n_steps = max(1, int(round(seg_dur)))
        mid_stopped = False
        for step in range(1, n_steps + 1):
            frac_t = step / n_steps
            tau = frac_t * seg_dur
            if tau <= a_dur:
                s_pos = 0.5 * (cruise_mps / a_dur) * (tau ** 2)
                spd = (cruise_mps / a_dur) * tau
                fwd_acc = cruise_mps / a_dur
            elif tau <= a_dur + c_dur:
                s_pos = a_dist + cruise_mps * (tau - a_dur)
                spd = cruise_mps
                fwd_acc = 0.0
            else:
                rem = seg_dur - tau
                s_pos = dist_m - 0.5 * (cruise_mps / d_dur) * (rem ** 2)
                spd = (cruise_mps / d_dur) * max(0.0, rem)
                fwd_acc = -(cruise_mps / d_dur)

            frac_d = max(0.0, min(1.0, s_pos / dist_m))
            lat = stn.latitude + frac_d * (nxt.latitude - stn.latitude)
            lon = stn.longitude + frac_d * (nxt.longitude - stn.longitude)

            # Inject unexpected mid-segment stop if requested
            if unexpected_stop and unexpected_stop[0] == idx and not mid_stopped and frac_d >= 0.45:
                mid_stopped = True
                for _ in range(int(unexpected_stop[1])):
                    _emit_loc(t_s, lat, lon, 0.0)
                    _emit_motion_step(t_s, 0.0, cruising=False)
                    t_s += 1.0

            _emit_loc(t_s, lat, lon, spd)
            _emit_motion_step(t_s, fwd_acc, cruising=(abs(fwd_acc) < 0.1))
            t_s += 1.0

    return {
        "is_synthetic": True,
        "synthetic_disclaimer": "SYNTHETIC TEST FIXTURE — NOT REAL FIELD OBSERVATIONS",
        "station_sequence": station_ids,
        "ground_truth": ground_truth,
        "locations": locations,
        "motions": motions,
    }


def generate_all_scenarios(network: MrtNetwork) -> dict[str, dict[str, Any]]:
    """Build all 14 Section 20.2 synthetic validation scenarios."""
    ewl_ag = ["EW24", "EW23", "EW22", "EW21", "EW20", "EW19", "EW18"]
    nel_ug = ["NE12", "NE13", "NE14", "NE15", "NE16", "NE17", "NE18"]
    ewl_changi = ["EW5", "EW4", "CG1", "CG2"]
    ccl_loop = ["CC27", "CC28", "NE1", "CC30", "CC31", "CC32"]

    scenarios: dict[str, dict[str, Any]] = {}

    # 1. Normal above-ground EWL
    s1 = _simulate_rail_trajectory(network, ewl_ag, seed=1)
    s1.update({"scenario": "01_normal_above_ground_ewl", "line_code": "EWL", "direction_hint": "reverse"})
    scenarios["01_normal_above_ground_ewl"] = s1

    # 2. Underground NEL without GPS
    s2 = _simulate_rail_trajectory(network, nel_ug, seed=2)
    for loc in s2["locations"]:
        loc["is_gnss_available"] = False
    s2.update({"scenario": "02_underground_no_gps_nel", "line_code": "NEL", "direction_hint": "forward"})
    scenarios["02_underground_no_gps_nel"] = s2

    # 3. GPS drift (~35-55 m lateral jitter)
    s3 = _simulate_rail_trajectory(network, ewl_ag[:5], seed=3)
    for i, loc in enumerate(s3["locations"]):
        loc["latitude"] += 0.00030 * math.sin(i * 0.4)
        loc["longitude"] += 0.00030 * math.cos(i * 0.4)
        loc["accuracy_m"] = 28.0
    s3.update({"scenario": "03_gps_drift", "line_code": "EWL", "direction_hint": "reverse"})
    scenarios["03_gps_drift"] = s3

    # 4. Stale GPS readings (fix_age_s = 12s & is_fresh = False)
    s4 = _simulate_rail_trajectory(network, ewl_ag[:4], seed=4)
    for i, loc in enumerate(s4["locations"]):
        if i % 4 == 1:
            loc["fix_age_s"] = 14.0
            loc["is_fresh"] = False
    s4.update({"scenario": "04_stale_gps_readings", "line_code": "EWL", "direction_hint": "reverse"})
    scenarios["04_stale_gps_readings"] = s4

    # 5. Missing sensor/GPS observation gap (skip fixes around EW22)
    s5 = _simulate_rail_trajectory(network, ["EW24", "EW23", "EW22", "EW21"], seed=5)
    ew22 = network.stations["EW22"]
    s5["locations"] = [
        l for l in s5["locations"]
        if math.hypot((l["latitude"] - ew22.latitude) * 111000, (l["longitude"] - ew22.longitude) * 111000) > 220.0
    ]
    s5.update({"scenario": "05_missing_observations_gap", "line_code": "EWL", "direction_hint": "reverse"})
    scenarios["05_missing_observations_gap"] = s5

    # 6. Train delays (55s dwell at EW22)
    s6 = _simulate_rail_trajectory(network, ["EW24", "EW23", "EW22", "EW21"], dwell_s=45.0, seed=6)
    s6.update({"scenario": "06_train_delays", "line_code": "EWL", "direction_hint": "reverse"})
    scenarios["06_train_delays"] = s6

    # 7. Unexpected tunnel/viaduct stop (22s stop between EW23 and EW22)
    s7 = _simulate_rail_trajectory(network, ["EW24", "EW23", "EW22"], unexpected_stop=(1, 22.0), seed=7)
    s7.update({"scenario": "07_unexpected_stop", "line_code": "EWL", "direction_hint": "reverse"})
    scenarios["07_unexpected_stop"] = s7

    # 8. Phone rotation in pocket
    s8 = _simulate_rail_trajectory(network, ["EW24", "EW23", "EW22"], rotate_phone=True, seed=8)
    s8.update({"scenario": "08_phone_rotation", "line_code": "EWL", "direction_hint": "reverse"})
    scenarios["08_phone_rotation"] = s8

    # 9. Passenger walking (~1.9 Hz gait accelerometer signal)
    motions_walk: list[dict[str, Any]] = []
    for k in range(25 * 20):
        tk = k / 25.0
        step_wave = 2.6 * math.sin(2.0 * math.pi * 1.9 * tk)
        motions_walk.append(
            {
                "sensor_type": "accelerometer",
                "utc_epoch_ms": BASE_UTC_MS + int(round(tk * 1000)),
                "elapsed_realtime_ns": BASE_ELAPSED_NS + int(round(tk * 1e9)),
                "x": 0.4 + 0.3 * step_wave,
                "y": 0.2 + 0.2 * step_wave,
                "z": 9.81 + step_wave,
            }
        )
    s9 = {
        "scenario": "09_passenger_walking",
        "is_synthetic": True,
        "synthetic_disclaimer": "SYNTHETIC TEST FIXTURE — NOT REAL FIELD OBSERVATIONS",
        "line_code": "EWL",
        "direction_hint": None,
        "station_sequence": [],
        "ground_truth": [],
        "locations": [],
        "motions": motions_walk,
    }
    scenarios["09_passenger_walking"] = s9

    # 10. Incorrect initial direction assumption (user picks forward while riding reverse)
    s10 = _simulate_rail_trajectory(network, ["EW24", "EW23", "EW22", "EW21"], seed=10)
    s10.update({"scenario": "10_wrong_direction_hint", "line_code": "EWL", "direction_hint": "forward"})
    scenarios["10_wrong_direction_hint"] = s10

    # 11. Branch-line journey (EWL Changi Airport branch)
    s11 = _simulate_rail_trajectory(network, ewl_changi, seed=11)
    s11.update({"scenario": "11_branch_line_ewl_changi", "line_code": "EWL", "direction_hint": "forward"})
    scenarios["11_branch_line_ewl_changi"] = s11

    # 12. Circular journey (CCL closing loop across CC28 -> NE1(CC29) -> CC30 -> CC31 -> CC32)
    s12 = _simulate_rail_trajectory(network, ccl_loop, seed=12)
    s12.update({"scenario": "12_circular_ccl6_loop", "line_code": "CCL", "direction_hint": "forward"})
    scenarios["12_circular_ccl6_loop"] = s12

    # 13. Application termination / crash recovery (left in 'recording' status)
    s13 = _simulate_rail_trajectory(network, ["EW24", "EW23"], seed=13)
    s13.update({"scenario": "13_app_termination_recovery", "line_code": "EWL", "direction_hint": "reverse", "simulate_crash": True})
    scenarios["13_app_termination_recovery"] = s13

    # 14. Incomplete journey (stops mid-segment before reaching next station)
    s14 = _simulate_rail_trajectory(network, ["EW24", "EW23", "EW22"], seed=14)
    s14["locations"] = s14["locations"][: int(len(s14["locations"]) * 0.65)]
    s14.update({"scenario": "14_incomplete_journey", "line_code": "EWL", "direction_hint": "reverse"})
    scenarios["14_incomplete_journey"] = s14

    return scenarios


def write_synthetic_suite(network_json: str | Path, out_dir: str | Path) -> Path:
    net = MrtNetwork.from_json(network_json)
    out = Path(out_dir)
    out.mkdir(parents=True, exist_ok=True)
    scenarios = generate_all_scenarios(net)
    manifest = {
        "disclaimer": "ALL FILES IN THIS DIRECTORY ARE SYNTHETIC FIXTURES FOR SOFTWARE VALIDATION ONLY.",
        "scenarios": [],
    }
    for name, payload in scenarios.items():
        p = out / f"{name}.json"
        p.write_text(json.dumps(payload, indent=2) + "\n", encoding="utf-8")
        manifest["scenarios"].append(
            {
                "name": name,
                "file": p.name,
                "line_code": payload["line_code"],
                "location_samples": len(payload["locations"]),
                "motion_samples": len(payload["motions"]),
            }
        )
    (out / "manifest.json").write_text(json.dumps(manifest, indent=2) + "\n", encoding="utf-8")
    return out / "manifest.json"
