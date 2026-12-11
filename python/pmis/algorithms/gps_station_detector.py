"""Deterministic GPS-based MRT station proximity, CPA passage, arrival & departure detector.

Algorithm ID: gps_passage_v1.0.0
Designed for above-ground MRT sections and open-sky viaducts. Explicitly refuses to
fabricate station IDs when GPS is unavailable (underground) or stale/inaccurate.
"""

from __future__ import annotations

from dataclasses import dataclass
from typing import Any

from pmis.mrt.network import MrtEdge, MrtNetwork, MrtStation, cpa_passage_fraction, haversine_m

ALGORITHM_VERSION = "gps_passage_v1.5.0"


@dataclass(frozen=True)
class GpsDetectorConfig:
    proximity_radius_m: float = 125.0
    exit_hysteresis_radius_m: float = 175.0
    max_accuracy_m: float = 35.0
    max_location_age_s: float = 5.0
    max_fix_gap_s: float = 5.0
    duplicate_coord_epsilon_m: float = 1.0
    stationary_speed_mps: float = 1.1
    departure_speed_mps: float = 1.6
    min_stationary_duration_s: float = 8.0
    unexpected_stop_min_duration_s: float = 12.0
    departure_confirm_fixes: int = 3
    max_departure_accuracy_m: float = 25.0


def _interpolate_timestamps(
    prev_fix: dict[str, Any],
    curr_fix: dict[str, Any],
    frac: float,
) -> tuple[int, int]:
    e1 = int(prev_fix["elapsed_realtime_ns"])
    e2 = int(curr_fix["elapsed_realtime_ns"])
    u1 = int(prev_fix["utc_epoch_ms"])
    u2 = int(curr_fix["utc_epoch_ms"])
    ev_e = int(round(e1 + frac * (e2 - e1)))
    ev_u = int(round(u1 + frac * (u2 - u1)))
    return ev_u, ev_e


def _confidence_from_fix(acc_m: float | None, min_dist_m: float, has_stop: bool) -> tuple[str, float]:
    """Return (confidence_level, uncalibrated_heuristic_score).

    Note: score is an uncalibrated heuristic in [0, 1], NOT a calibrated probability.
    """
    acc = acc_m if acc_m is not None else 25.0
    score = 1.0 - min(0.45, acc / 80.0) - min(0.35, min_dist_m / 250.0)
    if has_stop:
        score = min(0.99, score + 0.08)
    score = round(max(0.10, min(0.99, score)), 3)
    if acc <= 25.0 and min_dist_m <= 65.0:
        return "high", score
    if min_dist_m <= 110.0:
        return "probable", score
    return "ambiguous", score


def detect_stations_gps(
    network: MrtNetwork,
    line_code: str,
    locations: list[dict[str, Any]],
    direction_hint: str | None = None,
    boarding_station_id: str | None = None,
    config: GpsDetectorConfig | None = None,
) -> dict[str, Any]:
    """Detect station proximity, CPA passage, arrival, departure, multi-line auto-switch, and unexpected stops."""
    cfg = config or GpsDetectorConfig()
    is_auto_line = (line_code or "").upper() == "AUTO"
    active_line_code: str | None = None if is_auto_line else line_code
    if not is_auto_line:
        line_stations = network.operational_stations_on_line(line_code)
        if not line_stations:
            raise ValueError(f"Unknown or empty operational MRT line: {line_code}")
    else:
        line_stations = [s for s in network.stations.values() if s.operational_status == "operational"]

    events: list[dict[str, Any]] = []
    valid_fixes: list[dict[str, Any]] = []
    rejected_count = 0

    for fix in locations:
        if not fix.get("is_gnss_available", True):
            rejected_count += 1
            continue
        if not fix.get("is_fresh", True):
            rejected_count += 1
            continue
        age_s = fix.get("fix_age_s")
        if age_s is not None and float(age_s) > cfg.max_location_age_s:
            rejected_count += 1
            continue
        acc = fix.get("accuracy_m")
        if acc is not None and float(acc) > cfg.max_accuracy_m:
            rejected_count += 1
            continue
        if valid_fixes:
            prev_valid = valid_fixes[-1]
            dt_prev_s = (int(fix["elapsed_realtime_ns"]) - int(prev_valid["elapsed_realtime_ns"])) / 1e9
            if dt_prev_s > cfg.max_fix_gap_s:
                moved_m = haversine_m(
                    float(prev_valid["latitude"]),
                    float(prev_valid["longitude"]),
                    float(fix["latitude"]),
                    float(fix["longitude"]),
                )
                if moved_m < cfg.duplicate_coord_epsilon_m:
                    rejected_count += 1
                    continue
                if fix.get("provider", "gps") == "gps" and fix.get("speed_mps") is None:
                    rejected_count += 1
                    continue
        valid_fixes.append(fix)

    # If virtually no valid GPS fixes exist (e.g. underground journey), refuse to fabricate stations
    if not valid_fixes:
        return {
            "algorithm_version": ALGORITHM_VERSION,
            "inferred_direction": direction_hint,
            "events": [],
            "valid_fix_count": 0,
            "rejected_fix_count": rejected_count,
            "gps_available": False,
            "notes": "No valid fresh GNSS fixes within accuracy threshold; declined to fabricate station events.",
        }

    inferred_direction: str | None = direction_hint
    last_station_id: str | None = boarding_station_id
    visited_station_order: list[str] = []

    # Active station visit state
    active_stn: MrtStation | None = None
    entry_fix: dict[str, Any] | None = None
    best_dist_m: float = float("inf")
    best_cpa_utc: int | None = None
    best_cpa_ns: int | None = None
    best_cpa_uncertainty_s: float | None = None
    best_cpa_acc: float | None = None
    best_cpa_obs_ids: list[int] = []
    stationary_start_fix: dict[str, Any] | None = None
    arrival_emitted: bool = False
    pending_departure_fix: dict[str, Any] | None = None
    consecutive_departure_fixes: int = 0
    departure_fix: dict[str, Any] | None = None
    zone_fixes: list[dict[str, Any]] = []

    # Unexpected stop tracking (when outside all station zones)
    out_stop_start_fix: dict[str, Any] | None = None

    def _station_lines(sid: str) -> list[str]:
        seen: list[str] = []
        for lc, stns in ((k, network.operational_stations_on_line(k)) for k in network.lines):
            if any(s.station_id == sid for s in stns):
                seen.append(lc)
        return seen

    def _candidate_stations() -> list[MrtStation]:
        if active_line_code is None:
            return [s for s in network.stations.values() if s.operational_status == "operational"]
        if last_station_id is None:
            return network.operational_stations_on_line(active_line_code)
        edges = network.outgoing_edges(active_line_code, last_station_id, direction=inferred_direction)
        cands = [network.stations[last_station_id]] + [network.stations[e.to_station_id] for e in edges]
        return cands

    def _finalize_active_station(exit_fix: dict[str, Any]) -> None:
        nonlocal active_stn, entry_fix, best_dist_m, best_cpa_utc, best_cpa_ns
        nonlocal best_cpa_uncertainty_s, best_cpa_acc, best_cpa_obs_ids
        nonlocal stationary_start_fix, arrival_emitted, pending_departure_fix, consecutive_departure_fixes, departure_fix, zone_fixes
        nonlocal last_station_id, inferred_direction, active_line_code

        if active_stn is None or entry_fix is None:
            return

        # Infer or switch active line & direction from graph transition
        if last_station_id and last_station_id != active_stn.station_id:
            edge: MrtEdge | None = (
                network.get_edge(active_line_code, last_station_id, active_stn.station_id)
                if active_line_code
                else None
            )
            if edge is not None:
                inferred_direction = edge.direction
            else:
                path_cur = (
                    network.shortest_line_path(active_line_code, last_station_id, active_stn.station_id, direction=inferred_direction)
                    or network.shortest_line_path(active_line_code, last_station_id, active_stn.station_id, direction=None)
                    if active_line_code
                    else None
                )
                if not path_cur:
                    # Check other lines for AUTO detection or interchange line switch
                    for lc in network.lines:
                        e_other = network.get_edge(lc, last_station_id, active_stn.station_id)
                        if e_other is not None:
                            if active_line_code and active_line_code != lc:
                                events.append({
                                    "station_id": last_station_id,
                                    "event_type": "line_switch",
                                    "event_utc_ms": int(entry_fix["utc_epoch_ms"]),
                                    "event_elapsed_ns": int(entry_fix["elapsed_realtime_ns"]),
                                    "timestamp_uncertainty_s": 1.0,
                                    "detection_method": "gps_interchange_line_switch",
                                    "supporting_evidence": {
                                        "from_line": active_line_code,
                                        "to_line": lc,
                                        "via_station": last_station_id,
                                    },
                                    "confidence_level": "high",
                                    "confidence_score": 0.95,
                                    "gps_available": True,
                                    "source_observation_ids": [],
                                })
                            active_line_code = lc
                            inferred_direction = e_other.direction
                            break
        elif active_line_code is None:
            s_lines = _station_lines(active_stn.station_id)
            if len(s_lines) == 1:
                active_line_code = s_lines[0]

        has_stop = arrival_emitted
        conf_level, conf_score = _confidence_from_fix(best_cpa_acc, best_dist_m, has_stop)
        obs_ids = [int(f["obs_id"]) for f in zone_fixes if "obs_id" in f]

        events.append(
            {
                "station_id": active_stn.station_id,
                "event_type": "proximity_entry",
                "event_utc_ms": int(entry_fix["utc_epoch_ms"]),
                "event_elapsed_ns": int(entry_fix["elapsed_realtime_ns"]),
                "timestamp_uncertainty_s": 1.0,
                "detection_method": "gps_proximity_entry",
                "supporting_evidence": {"radius_m": cfg.proximity_radius_m},
                "confidence_level": conf_level,
                "confidence_score": conf_score,
                "gps_available": True,
                "source_observation_ids": [int(entry_fix["obs_id"])] if "obs_id" in entry_fix else [],
            }
        )

        if best_cpa_ns is not None and best_cpa_utc is not None:
            events.append(
                {
                    "station_id": active_stn.station_id,
                    "event_type": "coordinate_passage",
                    "event_utc_ms": best_cpa_utc,
                    "event_elapsed_ns": best_cpa_ns,
                    "timestamp_uncertainty_s": best_cpa_uncertainty_s,
                    "detection_method": "gps_cpa_interpolation",
                    "supporting_evidence": {
                        "closest_distance_m": round(best_dist_m, 2),
                        "accuracy_m": best_cpa_acc,
                    },
                    "confidence_level": conf_level,
                    "confidence_score": conf_score,
                    "gps_available": True,
                    "source_observation_ids": best_cpa_obs_ids or obs_ids[:2],
                }
            )

        if not has_stop:
            # Passed through without stopping (or speed remained above stationary threshold)
            events.append(
                {
                    "station_id": active_stn.station_id,
                    "event_type": "station_pass_through",
                    "event_utc_ms": best_cpa_utc or int(entry_fix["utc_epoch_ms"]),
                    "event_elapsed_ns": best_cpa_ns or int(entry_fix["elapsed_realtime_ns"]),
                    "timestamp_uncertainty_s": best_cpa_uncertainty_s or 1.5,
                    "detection_method": "gps_speed_no_dwell",
                    "supporting_evidence": {"closest_distance_m": round(best_dist_m, 2)},
                    "confidence_level": conf_level,
                    "confidence_score": conf_score,
                    "gps_available": True,
                    "source_observation_ids": obs_ids,
                }
            )
        elif departure_fix is not None:
            events.append(
                {
                    "station_id": active_stn.station_id,
                    "event_type": "station_departure",
                    "event_utc_ms": int(departure_fix["utc_epoch_ms"]),
                    "event_elapsed_ns": int(departure_fix["elapsed_realtime_ns"]),
                    "timestamp_uncertainty_s": 1.0,
                    "detection_method": "gps_speed_departure",
                    "supporting_evidence": {"speed_mps": departure_fix.get("speed_mps")},
                    "confidence_level": conf_level,
                    "confidence_score": conf_score,
                    "gps_available": True,
                    "source_observation_ids": [int(departure_fix["obs_id"])] if "obs_id" in departure_fix else [],
                }
            )

        # Check for skipped intermediate stations between last_station_id and active_stn
        if active_line_code and last_station_id and last_station_id != active_stn.station_id:
            path = network.shortest_line_path(active_line_code, last_station_id, active_stn.station_id, direction=inferred_direction)
            if path and len(path) > 2:
                for skipped_sid in path[1:-1]:
                    events.append(
                        {
                            "station_id": skipped_sid,
                            "event_type": "missing_station",
                            "event_utc_ms": int(entry_fix["utc_epoch_ms"]),
                            "event_elapsed_ns": int(entry_fix["elapsed_realtime_ns"]),
                            "timestamp_uncertainty_s": None,
                            "detection_method": "topology_gap_inference",
                            "supporting_evidence": {
                                "from_station": last_station_id,
                                "to_station": active_stn.station_id,
                            },
                            "confidence_level": "missing",
                            "confidence_score": 0.0,
                            "gps_available": False,
                            "detection_status": "missing",
                            "source_observation_ids": [],
                        }
                    )

        last_station_id = active_stn.station_id
        visited_station_order.append(active_stn.station_id)

        active_stn = None
        entry_fix = None
        best_dist_m = float("inf")
        best_cpa_utc = None
        best_cpa_ns = None
        best_cpa_uncertainty_s = None
        best_cpa_acc = None
        best_cpa_obs_ids = []
        stationary_start_fix = None
        arrival_emitted = False
        pending_departure_fix = None
        consecutive_departure_fixes = 0
        departure_fix = None
        zone_fixes = []

    def _effective_speed_mps(fix: dict[str, Any], prev: dict[str, Any] | None, is_post_gap: bool) -> float | None:
        raw = fix.get("speed_mps")
        raw_f = float(raw) if raw is not None else None
        if not is_post_gap and prev is not None and fix.get("is_gnss_available", True) and prev.get("is_gnss_available", True):
            dt_s = (int(fix["elapsed_realtime_ns"]) - int(prev["elapsed_realtime_ns"])) / 1e9
            acc_cur = float(fix.get("accuracy_m")) if fix.get("accuracy_m") is not None else 99.0
            acc_prv = float(prev.get("accuracy_m")) if prev.get("accuracy_m") is not None else 99.0
            if 0.5 <= dt_s <= 5.0 and acc_cur <= 15.0 and acc_prv <= 15.0 and (raw_f is None or raw_f < 0.5):
                derived = haversine_m(
                    float(prev["latitude"]),
                    float(prev["longitude"]),
                    float(fix["latitude"]),
                    float(fix["longitude"]),
                ) / dt_s
                if derived >= 3.0:
                    return derived
        return raw_f

    prev_fix: dict[str, Any] | None = None
    for fix in valid_fixes:
        lat = float(fix["latitude"])
        lon = float(fix["longitude"])
        is_post_gap = (
            prev_fix is not None
            and (int(fix["elapsed_realtime_ns"]) - int(prev_fix["elapsed_realtime_ns"])) / 1e9 > cfg.max_fix_gap_s
        )
        speed_f = _effective_speed_mps(fix, prev_fix, is_post_gap)

        if active_stn is not None:
            dist = haversine_m(lat, lon, active_stn.latitude, active_stn.longitude)
            if dist <= cfg.exit_hysteresis_radius_m:
                zone_fixes.append(fix)
                if prev_fix is not None and not is_post_gap:
                    frac, cpa_dist = cpa_passage_fraction(
                        float(prev_fix["latitude"]),
                        float(prev_fix["longitude"]),
                        lat,
                        lon,
                        active_stn.latitude,
                        active_stn.longitude,
                    )
                    if cpa_dist < best_dist_m:
                        best_dist_m = cpa_dist
                        best_cpa_utc, best_cpa_ns = _interpolate_timestamps(prev_fix, fix, frac)
                        dt_s = abs(int(fix["elapsed_realtime_ns"]) - int(prev_fix["elapsed_realtime_ns"])) / 1e9
                        spd_est = max(speed_f or 5.0, 2.0)
                        acc_val = float(fix.get("accuracy_m") or 15.0)
                        best_cpa_uncertainty_s = round(max(0.5 * dt_s, acc_val / spd_est * 0.5), 2)
                        best_cpa_acc = fix.get("accuracy_m")
                        best_cpa_obs_ids = [
                            int(x["obs_id"]) for x in (prev_fix, fix) if "obs_id" in x
                        ]
                if dist < best_dist_m:
                    best_dist_m = dist
                    best_cpa_utc = int(fix["utc_epoch_ms"])
                    best_cpa_ns = int(fix["elapsed_realtime_ns"])
                    best_cpa_acc = fix.get("accuracy_m")

                # Arrival / stationary detection inside zone
                if speed_f is not None and speed_f <= cfg.stationary_speed_mps:
                    if stationary_start_fix is None:
                        stationary_start_fix = fix
                    # Guard against canopy multipath departure spikes: reset pending departure if train is stationary again
                    pending_departure_fix = None
                    consecutive_departure_fixes = 0
                    departure_fix = None
                    dwell_s = (int(fix["elapsed_realtime_ns"]) - int(stationary_start_fix["elapsed_realtime_ns"])) / 1e9
                    if not arrival_emitted and dwell_s >= cfg.min_stationary_duration_s:
                        arrival_emitted = True
                        conf_level, conf_score = _confidence_from_fix(best_cpa_acc, best_dist_m, True)
                        events.append(
                            {
                                "station_id": active_stn.station_id,
                                "event_type": "station_arrival",
                                "event_utc_ms": int(stationary_start_fix["utc_epoch_ms"]),
                                "event_elapsed_ns": int(stationary_start_fix["elapsed_realtime_ns"]),
                                "timestamp_uncertainty_s": 1.0,
                                "detection_method": "gps_speed_dwell",
                                "supporting_evidence": {
                                    "stationary_speed_mps": speed_f,
                                    "distance_m": round(dist, 2),
                                },
                                "confidence_level": conf_level,
                                "confidence_score": conf_score,
                                "gps_available": True,
                                "source_observation_ids": [int(stationary_start_fix["obs_id"])] if "obs_id" in stationary_start_fix else [],
                            }
                        )
                elif (
                    not is_post_gap
                    and arrival_emitted
                    and departure_fix is None
                    and speed_f is not None
                    and speed_f >= cfg.departure_speed_mps
                    and (not fix.get("is_gnss_available", True) or float(fix.get("accuracy_m") or 0.0) <= cfg.max_departure_accuracy_m)
                ):
                    if pending_departure_fix is None:
                        pending_departure_fix = fix
                    consecutive_departure_fixes += 1
                    if consecutive_departure_fixes >= cfg.departure_confirm_fixes:
                        departure_fix = pending_departure_fix
                elif departure_fix is None:
                    pending_departure_fix = None
                    consecutive_departure_fixes = 0
                prev_fix = fix
                continue
            else:
                if arrival_emitted and departure_fix is None and not is_post_gap and (speed_f is None or speed_f >= cfg.departure_speed_mps):
                    departure_fix = pending_departure_fix or fix
                _finalize_active_station(fix)

        # Outside any active station zone: check candidate stations first, then full line if none
        cands = _candidate_stations()
        nearest_cand, cand_dist = min(
            ((s, haversine_m(lat, lon, s.latitude, s.longitude)) for s in cands),
            key=lambda x: x[1],
        )
        if cand_dist > cfg.proximity_radius_m:
            # Fallback search on active line, then across ALL lines (supports AUTO & interchange switches)
            all_nearest = (
                network.nearest_stations(lat, lon, line_code=active_line_code, limit=1)
                if active_line_code
                else network.nearest_stations(lat, lon, line_code=None, limit=1)
            )
            if all_nearest and all_nearest[0][1] <= cfg.proximity_radius_m:
                nearest_cand, cand_dist = all_nearest[0]
            elif active_line_code:
                any_nearest = network.nearest_stations(lat, lon, line_code=None, limit=1)
                if any_nearest and any_nearest[0][1] <= cfg.proximity_radius_m:
                    nearest_cand, cand_dist = any_nearest[0]

        if cand_dist <= cfg.proximity_radius_m and nearest_cand.station_id != last_station_id:
            # Close any pending unexpected stop outside station
            if out_stop_start_fix is not None:
                stop_dur = (int(fix["elapsed_realtime_ns"]) - int(out_stop_start_fix["elapsed_realtime_ns"])) / 1e9
                if stop_dur >= cfg.unexpected_stop_min_duration_s:
                    events.append(
                        {
                            "station_id": None,
                            "event_type": "unexpected_stop",
                            "event_utc_ms": int(out_stop_start_fix["utc_epoch_ms"]),
                            "event_elapsed_ns": int(out_stop_start_fix["elapsed_realtime_ns"]),
                            "timestamp_uncertainty_s": 1.5,
                            "detection_method": "gps_midsegment_stationary",
                            "supporting_evidence": {
                                "duration_s": round(stop_dur, 2),
                                "latitude": out_stop_start_fix["latitude"],
                                "longitude": out_stop_start_fix["longitude"],
                            },
                            "confidence_level": "high",
                            "confidence_score": 0.9,
                            "gps_available": True,
                            "source_observation_ids": [int(out_stop_start_fix["obs_id"])] if "obs_id" in out_stop_start_fix else [],
                        }
                    )
                out_stop_start_fix = None

            active_stn = nearest_cand
            entry_fix = fix
            zone_fixes = [fix]
            best_dist_m = cand_dist
            best_cpa_utc = int(fix["utc_epoch_ms"])
            best_cpa_ns = int(fix["elapsed_realtime_ns"])
            best_cpa_acc = fix.get("accuracy_m")
            best_cpa_uncertainty_s = 1.0
            if speed_f is not None and speed_f <= cfg.stationary_speed_mps:
                stationary_start_fix = fix
        else:
            # Track unexpected mid-segment stop when far from every station on the line
            line_min_dist = min(haversine_m(lat, lon, s.latitude, s.longitude) for s in line_stations)
            if line_min_dist > cfg.exit_hysteresis_radius_m and speed_f is not None and speed_f <= cfg.stationary_speed_mps:
                if out_stop_start_fix is None:
                    out_stop_start_fix = fix
            else:
                if out_stop_start_fix is not None:
                    stop_dur = (int(fix["elapsed_realtime_ns"]) - int(out_stop_start_fix["elapsed_realtime_ns"])) / 1e9
                    if stop_dur >= cfg.unexpected_stop_min_duration_s:
                        events.append(
                            {
                                "station_id": None,
                                "event_type": "unexpected_stop",
                                "event_utc_ms": int(out_stop_start_fix["utc_epoch_ms"]),
                                "event_elapsed_ns": int(out_stop_start_fix["elapsed_realtime_ns"]),
                                "timestamp_uncertainty_s": 1.5,
                                "detection_method": "gps_midsegment_stationary",
                                "supporting_evidence": {
                                    "duration_s": round(stop_dur, 2),
                                    "latitude": out_stop_start_fix["latitude"],
                                    "longitude": out_stop_start_fix["longitude"],
                                },
                                "confidence_level": "high",
                                "confidence_score": 0.9,
                                "gps_available": True,
                                "source_observation_ids": [int(out_stop_start_fix["obs_id"])] if "obs_id" in out_stop_start_fix else [],
                            }
                        )
                    out_stop_start_fix = None

        prev_fix = fix

    if active_stn is not None and valid_fixes:
        _finalize_active_station(valid_fixes[-1])

    events.sort(key=lambda e: int(e["event_elapsed_ns"]))
    return {
        "algorithm_version": ALGORITHM_VERSION,
        "active_line_code": active_line_code,
        "inferred_direction": inferred_direction,
        "events": events,
        "valid_fix_count": len(valid_fixes),
        "rejected_fix_count": rejected_count,
        "gps_available": True,
    }
