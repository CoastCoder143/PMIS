"""Viterbi / Hidden Markov Model (HMM) multi-sensor MRT station sequence matcher.

Algorithm ID: hmm_fusion_v1.0.0
Jointly fuses IMU station dwells, GPS fixes, passive Wi-Fi BSSID fingerprints,
Cellular CellInfo fingerprints, manual confirmations, and inter-station travel-time
priors via monotonic Viterbi dynamic programming.
"""

from __future__ import annotations

import json
import math
from collections import defaultdict
from typing import Any

from pmis.algorithms.radio_fingerprinter import (
    canonical_cell_key,
    is_excluded_wifi_ap,
    is_fixed_infrastructure_ssid,
)
from pmis.mrt.network import MrtNetwork, haversine_m

HMM_ALGORITHM_VERSION = "hmm_fusion_v1.0.0"


def ordered_line_stations(network: MrtNetwork, line_code: str, branch_name: str | None = None) -> list[str]:
    """Return operational station IDs along the line's main sequence in forward track order."""
    preferred_branches = (branch_name,) if branch_name else ("mainline", "loop")
    entries = [
        m
        for m in network.memberships
        if m.get("line_code") == line_code
        and m.get("branch_name") in preferred_branches
        and m.get("sequence_index") is not None
        and m.get("station_id") in network.stations
        and network.stations[m["station_id"]].operational_status == "operational"
    ]
    if not entries:
        return network.operational_stations_on_line(line_code)
    entries.sort(key=lambda m: int(m["sequence_index"]))
    out: list[str] = []
    seen: set[str] = set()
    for m in entries:
        sid = m["station_id"]
        if sid not in seen:
            seen.add(sid)
            out.append(sid)
    return out


def _score_wifi_window(
    obs_list: list[dict[str, Any]],
    wifi_idx: dict[str, list[dict[str, Any]]],
    hotspot_bssids: set[str],
    fixed_infra_weight: float = 1.35,
) -> tuple[dict[str, float], dict[str, int]]:
    latest_by_bssid: dict[str, dict[str, Any]] = {}
    for o in obs_list:
        b = str(o.get("bssid") or "").lower()
        if not b or b in hotspot_bssids or is_excluded_wifi_ap(b, o.get("ssid")):
            continue
        prev = latest_by_bssid.get(b)
        if prev is None or int(o["elapsed_realtime_ns"]) > int(prev["elapsed_realtime_ns"]):
            latest_by_bssid[b] = o

    scores: dict[str, float] = defaultdict(float)
    counts: dict[str, int] = defaultdict(int)
    for b, obs in latest_by_bssid.items():
        fps = wifi_idx.get(b)
        if not fps or len(fps) > 1:
            continue
        fp = fps[0]
        rssi = int(obs["rssi_dbm"])
        rssi_bonus = max(0, min(45, rssi + 95)) / 45.0
        diff_pen = min(0.45, abs(rssi - float(fp["avg_rssi_dbm"])) / 30.0)
        sample_boost = 1.15 if int(fp.get("sample_count", 1)) >= 2 else 1.0
        infra_boost = (
            fixed_infra_weight
            if is_fixed_infrastructure_ssid(obs.get("ssid")) or is_fixed_infrastructure_ssid(fp.get("ssid"))
            else 1.0
        )
        score = max(0.25, (0.65 + 0.85 * rssi_bonus) - diff_pen) * sample_boost * infra_boost
        sid = fp["station_id"]
        scores[sid] += score
        counts[sid] += 1
    return dict(scores), dict(counts)


def _score_cell_window(
    obs_list: list[dict[str, Any]],
    cell_idx: dict[str, list[dict[str, Any]]],
) -> tuple[dict[str, float], dict[str, int]]:
    latest_by_key: dict[str, dict[str, Any]] = {}
    for o in obs_list:
        ck = canonical_cell_key(o)
        if not ck:
            continue
        prev = latest_by_key.get(ck)
        if prev is None or int(o["elapsed_realtime_ns"]) > int(prev["elapsed_realtime_ns"]):
            latest_by_key[ck] = o

    scores: dict[str, float] = defaultdict(float)
    counts: dict[str, int] = defaultdict(int)
    for ck, obs in latest_by_key.items():
        fps = cell_idx.get(ck)
        if not fps:
            continue
        spec = 1.0 / len(fps)
        rsrp = float(obs["rsrp_dbm"] if obs.get("rsrp_dbm") is not None else obs.get("rssi_dbm", -110))
        reg_boost = 1.15 if obs.get("is_registered") else 0.85
        for fp in fps:
            diff_pen = min(0.50, abs(rsrp - float(fp["avg_rsrp_dbm"])) / 35.0)
            cscore = max(0.15, (1.20 * spec) - 0.4 * diff_pen) * reg_boost
            sid = fp["station_id"]
            scores[sid] += cscore
            counts[sid] += 1
    return dict(scores), dict(counts)


def _run_viterbi_direction(
    network: MrtNetwork,
    station_seq: list[str],
    stops: list[dict[str, Any]],
    emissions: list[dict[str, float]],
    prior_edge_seconds: dict[tuple[str, str], float] | None,
) -> tuple[float, list[int], list[float]]:
    n_stops = len(stops)
    n_stns = len(station_seq)
    if n_stops == 0 or n_stns == 0:
        return float("-inf"), [], []

    def expected_cycle_s(idx_from: int, idx_to: int) -> float:
        total = 0.0
        for k in range(idx_from, idx_to):
            s1_id, s2_id = station_seq[k], station_seq[k + 1]
            if prior_edge_seconds and (s1_id, s2_id) in prior_edge_seconds:
                total += prior_edge_seconds[(s1_id, s2_id)]
            else:
                st1, st2 = network.stations[s1_id], network.stations[s2_id]
                dist_m = haversine_m(st1.latitude, st1.longitude, st2.latitude, st2.longitude)
                total += (dist_m / 16.5) + 66.0
        return total

    dp = [[float("-inf")] * n_stns for _ in range(n_stops)]
    back = [[-1] * n_stns for _ in range(n_stops)]

    for j, sid in enumerate(station_seq):
        dp[0][j] = emissions[0].get(sid, 0.0)

    for i in range(1, n_stops):
        dt_obs = (int(stops[i]["start_elapsed_ns"]) - int(stops[i - 1]["start_elapsed_ns"])) / 1e9
        for j, sid_cur in enumerate(station_seq):
            em = emissions[i].get(sid_cur, 0.0)
            best_val = float("-inf")
            best_prev = -1
            # step=0 allows absorbing an occasional split IMU dwell at the same station when close in time
            if dt_obs <= 75.0 and dp[i - 1][j] != float("-inf"):
                mu0 = max(15.0, dt_obs)
                cand0 = dp[i - 1][j] - 10.0 - 0.5 * ((dt_obs - mu0) / 25.0) ** 2 + em
                best_val = cand0
                best_prev = j
            for step in (1, 2, 3):
                p = j - step
                if p < 0 or dp[i - 1][p] == float("-inf"):
                    continue
                mu = expected_cycle_s(p, j)
                sigma = 35.0 * math.sqrt(step)
                trans = -0.5 * ((dt_obs - mu) / sigma) ** 2 - 3.5 * (step - 1)
                cand = dp[i - 1][p] + trans + em
                if cand > best_val:
                    best_val = cand
                    best_prev = p
            dp[i][j] = best_val
            back[i][j] = best_prev

    best_last = max(range(n_stns), key=lambda j: dp[n_stops - 1][j])
    best_total = dp[n_stops - 1][best_last]
    if best_total == float("-inf"):
        return float("-inf"), [], []

    path = [0] * n_stops
    cur = best_last
    for i in range(n_stops - 1, -1, -1):
        path[i] = cur
        cur = back[i][cur]

    # Backward max-product DP for exact full-sequence counterfactual confidence margins
    bwd = [[float("-inf")] * n_stns for _ in range(n_stops)]
    for j in range(n_stns):
        bwd[n_stops - 1][j] = emissions[n_stops - 1].get(station_seq[j], 0.0)
    for i in range(n_stops - 2, -1, -1):
        dt_obs = (int(stops[i + 1]["start_elapsed_ns"]) - int(stops[i]["start_elapsed_ns"])) / 1e9
        for p, sid_p in enumerate(station_seq):
            em_p = emissions[i].get(sid_p, 0.0)
            best_b = float("-inf")
            if dt_obs <= 75.0 and bwd[i + 1][p] != float("-inf"):
                mu0 = max(15.0, dt_obs)
                best_b = max(best_b, em_p - 10.0 - 0.5 * ((dt_obs - mu0) / 25.0) ** 2 + bwd[i + 1][p])
            for step in (1, 2, 3):
                j = p + step
                if j >= n_stns or bwd[i + 1][j] == float("-inf"):
                    continue
                mu = expected_cycle_s(p, j)
                sigma = 35.0 * math.sqrt(step)
                trans = -0.5 * ((dt_obs - mu) / sigma) ** 2 - 3.5 * (step - 1)
                cand = em_p + trans + bwd[i + 1][j]
                if cand > best_b:
                    best_b = cand
            bwd[i][p] = best_b

    margins = []
    for i in range(n_stops):
        chosen = path[i]
        alt_best = float("-inf")
        for j, sid_j in enumerate(station_seq):
            if j == chosen:
                continue
            if dp[i][j] == float("-inf") or bwd[i][j] == float("-inf"):
                continue
            full_j = dp[i][j] + bwd[i][j] - emissions[i].get(sid_j, 0.0)
            if full_j > alt_best:
                alt_best = full_j
        margins.append(max(0.0, best_total - alt_best) if alt_best != float("-inf") else 20.0)

    return best_total, path, margins


def fuse_journey_hmm(
    network: MrtNetwork,
    line_code: str,
    stops: list[dict[str, Any]],
    locations: list[dict[str, Any]],
    wifi_obs: list[dict[str, Any]],
    cell_obs: list[dict[str, Any]],
    wifi_fps: list[dict[str, Any]],
    cell_fps: list[dict[str, Any]],
    manual_confirmations: list[dict[str, Any]] | None = None,
    prior_edge_seconds: dict[tuple[str, str], float] | None = None,
    direction_hint: str | None = None,
) -> dict[str, Any]:
    """Match a chronological list of detected stops to ordered MRT stations via Viterbi HMM."""
    if not stops:
        return {
            "algorithm_version": HMM_ALGORITHM_VERSION,
            "line_code": line_code,
            "direction": direction_hint,
            "matched_stops": [],
            "missing_stations": [],
            "total_score": 0.0,
        }

    fwd_seq = ordered_line_stations(network, line_code)
    rev_seq = list(reversed(fwd_seq))
    if direction_hint == "forward":
        cand_seqs = [("forward", fwd_seq)]
    elif direction_hint == "reverse":
        cand_seqs = [("reverse", rev_seq)]
    else:
        cand_seqs = [("forward", fwd_seq), ("reverse", rev_seq)]

    wifi_idx: dict[str, list[dict[str, Any]]] = defaultdict(list)
    hotspot_bssids: set[str] = set()
    for fp in wifi_fps:
        b = str(fp["bssid"]).lower()
        if is_excluded_wifi_ap(b, fp.get("ssid")):
            continue
        if fp.get("is_mobile_hotspot"):
            hotspot_bssids.add(b)
        wifi_idx[b].append(fp)

    cell_idx: dict[str, list[dict[str, Any]]] = defaultdict(list)
    for fp in cell_fps:
        if fp.get("cell_key"):
            cell_idx[fp["cell_key"]].append(fp)

    fresh_gps = [
        loc
        for loc in locations
        if loc.get("provider") == "gps"
        and loc.get("is_fresh", 1)
        and (loc.get("accuracy_m") is None or float(loc["accuracy_m"]) <= 25.0)
    ]
    manuals = [m for m in (manual_confirmations or []) if m.get("confirmed_station_id")]

    all_station_ids = set(fwd_seq)
    emissions: list[dict[str, float]] = []
    stop_meta: list[dict[str, Any]] = []

    for st in stops:
        s_ns = int(st["start_elapsed_ns"])
        e_ns = int(st["end_elapsed_ns"])
        em: dict[str, float] = {sid: 0.0 for sid in all_station_ids}

        # 1. Manual confirmations inside [start - 20s, end + 20s]
        man_hits = [
            m
            for m in manuals
            if (s_ns - 20_000_000_000) <= int(m["confirmed_elapsed_ns"]) <= (e_ns + 20_000_000_000)
        ]
        man_sids = {m["confirmed_station_id"] for m in man_hits}
        if man_sids:
            for sid in all_station_ids:
                em[sid] += 18.0 if sid in man_sids else -12.0

        # 2. Fresh GPS fixes inside [start - 10s, end + 10s]
        gps_win = [
            g for g in fresh_gps if (s_ns - 10_000_000_000) <= int(g["elapsed_realtime_ns"]) <= (e_ns + 10_000_000_000)
        ]
        gps_coords: tuple[float, float] | None = None
        if gps_win:
            lats = sorted(float(g["latitude"]) for g in gps_win)
            lons = sorted(float(g["longitude"]) for g in gps_win)
            gps_coords = (lats[len(lats) // 2], lons[len(lons) // 2])
            for sid in all_station_ids:
                stn = network.stations[sid]
                dist = haversine_m(gps_coords[0], gps_coords[1], stn.latitude, stn.longitude)
                if dist <= 160.0:
                    em[sid] += 14.0 * max(0.2, 1.0 - dist / 180.0)
                elif dist > 450.0:
                    em[sid] -= 14.0

        # 3. Passive Wi-Fi scan matches inside [start - 15s, end + 15s]
        wifi_win = [
            w for w in wifi_obs if (s_ns - 15_000_000_000) <= int(w["elapsed_realtime_ns"]) <= (e_ns + 15_000_000_000)
        ]
        wifi_scores, wifi_counts = _score_wifi_window(wifi_win, wifi_idx, hotspot_bssids)
        for sid, ws in wifi_scores.items():
            if sid in em:
                em[sid] += 2.5 * min(6.0, ws)

        # 4. Passive CellInfo matches inside [start - 10s, end + 10s]
        cell_win = [
            c for c in cell_obs if (s_ns - 10_000_000_000) <= int(c["elapsed_realtime_ns"]) <= (e_ns + 10_000_000_000)
        ]
        cell_scores, cell_counts = _score_cell_window(cell_win, cell_idx)
        for sid, cs in cell_scores.items():
            if sid in em:
                em[sid] += 1.5 * min(3.0, cs)

        emissions.append(em)
        stop_meta.append({
            "man_sids": man_sids,
            "gps_coords": gps_coords,
            "wifi_counts": wifi_counts,
            "cell_counts": cell_counts,
        })

    best_dir = cand_seqs[0][0]
    best_seq = cand_seqs[0][1]
    best_score = float("-inf")
    best_path: list[int] = []
    best_margins: list[float] = []

    for dir_name, seq in cand_seqs:
        sc, path, margins = _run_viterbi_direction(network, seq, stops, emissions, prior_edge_seconds)
        if sc > best_score:
            best_score = sc
            best_dir = dir_name
            best_seq = seq
            best_path = path
            best_margins = margins

    if not best_path:
        return {
            "algorithm_version": HMM_ALGORITHM_VERSION,
            "line_code": line_code,
            "direction": best_dir,
            "matched_stops": [],
            "missing_stations": [],
            "total_score": 0.0,
            "unmatched_reason": f"No monotonic sequence of {len(stops)} stops fits within line {line_code} ({len(fwd_seq)} stations)",
        }

    matched_stops: list[dict[str, Any]] = []
    missing_stations: list[dict[str, Any]] = []

    for i, st in enumerate(stops):
        idx = best_path[i]
        sid = best_seq[idx]
        stn = network.stations[sid]
        meta = stop_meta[i]
        gps_dist = None
        if meta["gps_coords"] is not None:
            gps_dist = round(haversine_m(meta["gps_coords"][0], meta["gps_coords"][1], stn.latitude, stn.longitude), 1)
        has_man = sid in meta["man_sids"]
        has_gps = gps_dist is not None and gps_dist <= 160.0
        w_cnt = meta["wifi_counts"].get(sid, 0)
        c_cnt = meta["cell_counts"].get(sid, 0)
        margin = best_margins[i]

        sources = []
        if has_man:
            sources.append("Manual")
        if has_gps:
            sources.append(f"GPS({gps_dist:.0f}m)")
        if w_cnt > 0:
            sources.append(f"WiFi({w_cnt})")
        if c_cnt > 0:
            sources.append(f"Cell({c_cnt})")
        if not sources:
            sources.append("HMM-Seq")

        if has_man:
            conf = "confirmed"
        elif (has_gps or w_cnt >= 2) and margin >= 4.0:
            conf = "high"
        elif margin >= 2.0 or w_cnt >= 1 or c_cnt >= 1:
            conf = "probable"
        else:
            conf = "ambiguous"

        if i > 0 and idx - best_path[i - 1] > 1:
            for skipped_idx in range(best_path[i - 1] + 1, idx):
                sk_id = best_seq[skipped_idx]
                missing_stations.append({
                    "station_id": sk_id,
                    "station_name": network.stations[sk_id].station_name,
                    "between_stops": [best_seq[best_path[i - 1]], sid],
                })

        matched_stops.append({
            "station_id": sid,
            "station_name": stn.station_name,
            "start_utc_ms": int(st["start_utc_ms"]),
            "end_utc_ms": int(st["end_utc_ms"]),
            "start_elapsed_ns": int(st["start_elapsed_ns"]),
            "end_elapsed_ns": int(st["end_elapsed_ns"]),
            "dwell_s": round((int(st["end_elapsed_ns"]) - int(st["start_elapsed_ns"])) / 1e9, 1),
            "confidence": conf,
            "margin": round(margin, 2),
            "evidence": "+".join(sources),
            "wifi_aps": w_cnt,
            "cell_towers": c_cnt,
            "gps_dist_m": gps_dist,
        })

    return {
        "algorithm_version": HMM_ALGORITHM_VERSION,
        "line_code": line_code,
        "direction": best_dir,
        "matched_stops": matched_stops,
        "missing_stations": missing_stations,
        "total_score": round(best_score, 2),
    }


def _extract_transfer_boundaries(
    step_timestamps_ns: list[int] | None,
    line_switch_events: list[dict[str, Any]] | None,
    min_walk_steps: int = 60,
    max_step_gap_ns: int = 30_000_000_000,
) -> list[dict[str, Any]]:
    """Detect physical interchange transfer walks and explicit line_switch boundaries."""
    boundaries: list[dict[str, Any]] = []
    if step_timestamps_ns:
        sorted_steps = sorted(int(ns) for ns in step_timestamps_ns)
        clusters: list[dict[str, int]] = []
        for ns in sorted_steps:
            if not clusters or (ns - clusters[-1]["end_ns"]) > max_step_gap_ns:
                clusters.append({"start_ns": ns, "end_ns": ns, "steps": 1})
            else:
                clusters[-1]["end_ns"] = ns
                clusters[-1]["steps"] += 1
        for cl in clusters:
            if cl["steps"] >= min_walk_steps:
                boundaries.append({
                    "split_ns": (cl["start_ns"] + cl["end_ns"]) // 2,
                    "start_ns": cl["start_ns"],
                    "end_ns": cl["end_ns"],
                    "walk_steps": cl["steps"],
                    "duration_s": round((cl["end_ns"] - cl["start_ns"]) / 1e9, 1),
                    "source": "step_walk_burst",
                    "from_line": None,
                    "to_line": None,
                    "via_station": None,
                })

    for ev in sorted(line_switch_events or [], key=lambda e: int(e["event_elapsed_ns"])):
        ev_ns = int(ev["event_elapsed_ns"])
        meta: dict[str, Any] = {}
        raw_json = ev.get("supporting_evidence_json")
        if isinstance(raw_json, str) and raw_json.strip():
            try:
                meta = json.loads(raw_json)
            except Exception:
                meta = {}
        from_line = meta.get("from_line")
        to_line = meta.get("to_line")
        via_stn = meta.get("via_station") or ev.get("station_id")

        nearby = [
            b for b in boundaries
            if -480_000_000_000 <= (b["split_ns"] - ev_ns) <= 180_000_000_000
        ]
        if nearby:
            best_b = min(nearby, key=lambda b: abs(b["split_ns"] - ev_ns))
            best_b["from_line"] = best_b["from_line"] or from_line
            best_b["to_line"] = best_b["to_line"] or to_line
            best_b["via_station"] = best_b["via_station"] or via_stn
        else:
            boundaries.append({
                "split_ns": ev_ns,
                "start_ns": ev_ns,
                "end_ns": ev_ns,
                "walk_steps": 0,
                "duration_s": 0.0,
                "source": "line_switch_event",
                "from_line": from_line,
                "to_line": to_line,
                "via_station": via_stn,
            })

    boundaries.sort(key=lambda b: b["split_ns"])
    return boundaries


def _infer_leg_line_code(
    network: MrtNetwork,
    leg_stops: list[dict[str, Any]],
    locations: list[dict[str, Any]],
    wifi_obs: list[dict[str, Any]],
    wifi_idx: dict[str, list[dict[str, Any]]],
    hotspot_bssids: set[str],
    manuals: list[dict[str, Any]],
    hint_line: str | None = None,
    fallback_line: str = "EWL",
) -> str:
    """Identify the most probable MRT line for a single contiguous leg using manuals, GPS, and Wi-Fi."""
    if not leg_stops:
        return hint_line or fallback_line
    t0 = int(leg_stops[0]["start_elapsed_ns"]) - 30_000_000_000
    t1 = int(leg_stops[-1]["end_elapsed_ns"]) + 30_000_000_000

    stn_lines: dict[str, set[str]] = defaultdict(set)
    for m in network.memberships:
        if m.get("branch_name") == "non_operational":
            continue
        sid = m.get("station_id")
        if sid in network.stations and network.stations[sid].operational_status == "operational":
            stn_lines[sid].add(m["line_code"])

    line_scores: dict[str, float] = defaultdict(float)
    if hint_line and hint_line in network.lines:
        line_scores[hint_line] += 6.0

    # Manuals inside leg
    for m in manuals:
        ens = int(m["confirmed_elapsed_ns"])
        if t0 <= ens <= t1:
            sid = m.get("confirmed_station_id")
            ls = stn_lines.get(sid, set())
            pts = 10.0 if len(ls) == 1 else 2.5
            for lc in ls:
                line_scores[lc] += pts

    # Fresh GPS near operational stations during each stop in the leg
    fresh_gps = [
        loc
        for loc in locations
        if loc.get("provider") == "gps"
        and loc.get("is_fresh", 1)
        and (loc.get("accuracy_m") is None or float(loc["accuracy_m"]) <= 25.0)
        and t0 <= int(loc["elapsed_realtime_ns"]) <= t1
    ]
    for st in leg_stops:
        s_ns, e_ns = int(st["start_elapsed_ns"]), int(st["end_elapsed_ns"])
        win = [g for g in fresh_gps if (s_ns - 10_000_000_000) <= int(g["elapsed_realtime_ns"]) <= (e_ns + 10_000_000_000)]
        if not win:
            continue
        lat = sorted(float(g["latitude"]) for g in win)[len(win) // 2]
        lon = sorted(float(g["longitude"]) for g in win)[len(win) // 2]
        near_sid = None
        best_d = 160.0
        for sid, stn in network.stations.items():
            if stn.operational_status != "operational":
                continue
            d = haversine_m(lat, lon, stn.latitude, stn.longitude)
            if d < best_d:
                best_d = d
                near_sid = sid
        if near_sid:
            ls = stn_lines.get(near_sid, set())
            pts = 6.0 if len(ls) == 1 else 1.5
            for lc in ls:
                line_scores[lc] += pts

        w_win = [w for w in wifi_obs if (s_ns - 15_000_000_000) <= int(w["elapsed_realtime_ns"]) <= (e_ns + 15_000_000_000)]
        w_scores, _ = _score_wifi_window(w_win, wifi_idx, hotspot_bssids)
        for sid, ws in w_scores.items():
            ls = stn_lines.get(sid, set())
            factor = 2.0 if len(ls) == 1 else 0.5
            for lc in ls:
                line_scores[lc] += min(3.0, ws) * factor

    # Exclude lines with fewer stations than detected stops in this leg
    valid_candidates = [
        (sc, lc)
        for lc, sc in line_scores.items()
        if len(ordered_line_stations(network, lc)) >= len(leg_stops)
    ]
    if valid_candidates:
        valid_candidates.sort(reverse=True)
        return valid_candidates[0][1]
    return hint_line or fallback_line


def fuse_multiline_journey_hmm(
    network: MrtNetwork,
    stops: list[dict[str, Any]],
    locations: list[dict[str, Any]],
    wifi_obs: list[dict[str, Any]],
    cell_obs: list[dict[str, Any]],
    wifi_fps: list[dict[str, Any]],
    cell_fps: list[dict[str, Any]],
    manual_confirmations: list[dict[str, Any]] | None = None,
    line_switch_events: list[dict[str, Any]] | None = None,
    step_timestamps_ns: list[int] | None = None,
    prior_edge_seconds: dict[tuple[str, str], float] | None = None,
    fallback_line_code: str = "EWL",
) -> dict[str, Any]:
    """Split a multi-line MRT journey across interchange walks / line switches and run per-leg HMM."""
    if not stops:
        return {
            "algorithm_version": "hmm_multiline_v1.0.0",
            "line_code": "AUTO",
            "direction": "multi",
            "legs": [],
            "transfers": [],
            "matched_stops": [],
            "missing_stations": [],
            "total_score": 0.0,
        }

    wifi_idx: dict[str, list[dict[str, Any]]] = defaultdict(list)
    hotspot_bssids: set[str] = set()
    for fp in wifi_fps:
        b = str(fp["bssid"]).lower()
        if is_excluded_wifi_ap(b, fp.get("ssid")):
            continue
        if fp.get("is_mobile_hotspot"):
            hotspot_bssids.add(b)
        wifi_idx[b].append(fp)
    manuals = [m for m in (manual_confirmations or []) if m.get("confirmed_station_id")]

    raw_bounds = _extract_transfer_boundaries(step_timestamps_ns, line_switch_events)
    first_stop_ns = int(stops[0]["start_elapsed_ns"])
    last_stop_ns = int(stops[-1]["end_elapsed_ns"])
    active_bounds = [
        b for b in raw_bounds
        if first_stop_ns < b["split_ns"] < last_stop_ns
    ]

    leg_groups: list[tuple[list[dict[str, Any]], dict[str, Any] | None]] = []
    cur_start_idx = 0
    for b in active_bounds:
        split_idx = cur_start_idx
        while split_idx < len(stops):
            stop_center_ns = (int(stops[split_idx]["start_elapsed_ns"]) + int(stops[split_idx]["end_elapsed_ns"])) // 2
            if stop_center_ns >= b["split_ns"]:
                break
            split_idx += 1
        if cur_start_idx < split_idx < len(stops):
            leg_groups.append((stops[cur_start_idx:split_idx], b))
            cur_start_idx = split_idx
    leg_groups.append((stops[cur_start_idx:], None))

    if len(leg_groups) == 1:
        lc = _infer_leg_line_code(
            network, leg_groups[0][0], locations, wifi_obs, wifi_idx, hotspot_bssids, manuals,
            fallback_line=fallback_line_code,
        )
        res = fuse_journey_hmm(
            network=network,
            line_code=lc,
            stops=stops,
            locations=locations,
            wifi_obs=wifi_obs,
            cell_obs=cell_obs,
            wifi_fps=wifi_fps,
            cell_fps=cell_fps,
            manual_confirmations=manual_confirmations,
            prior_edge_seconds=prior_edge_seconds,
        )
        for m in res["matched_stops"]:
            m["line_code"] = lc
            m["leg_index"] = 1
        return {
            **res,
            "legs": [{"leg_index": 1, "line_code": lc, "direction": res["direction"], "stops": len(res["matched_stops"])}],
            "transfers": [],
        }

    stitched_stops: list[dict[str, Any]] = []
    stitched_missing: list[dict[str, Any]] = []
    legs_summary: list[dict[str, Any]] = []
    transfers_summary: list[dict[str, Any]] = []
    total_score = 0.0
    prev_hint: str | None = active_bounds[0].get("from_line") if active_bounds else None

    for leg_idx, (leg_stops, out_bound) in enumerate(leg_groups, start=1):
        t_lo = int(leg_stops[0]["start_elapsed_ns"]) - 45_000_000_000
        t_hi = int(leg_stops[-1]["end_elapsed_ns"]) + 45_000_000_000
        if prev_hint is None and leg_idx > 1 and leg_groups[leg_idx - 2][1] is not None:
            prev_hint = leg_groups[leg_idx - 2][1].get("to_line")
        lc = _infer_leg_line_code(
            network=network,
            leg_stops=leg_stops,
            locations=locations,
            wifi_obs=wifi_obs,
            wifi_idx=wifi_idx,
            hotspot_bssids=hotspot_bssids,
            manuals=manuals,
            hint_line=prev_hint,
            fallback_line=fallback_line_code,
        )
        leg_res = fuse_journey_hmm(
            network=network,
            line_code=lc,
            stops=leg_stops,
            locations=[g for g in locations if t_lo <= int(g["elapsed_realtime_ns"]) <= t_hi],
            wifi_obs=[w for w in wifi_obs if t_lo <= int(w["elapsed_realtime_ns"]) <= t_hi],
            cell_obs=[c for c in cell_obs if t_lo <= int(c["elapsed_realtime_ns"]) <= t_hi],
            wifi_fps=wifi_fps,
            cell_fps=cell_fps,
            manual_confirmations=[m for m in manuals if t_lo <= int(m["confirmed_elapsed_ns"]) <= t_hi],
            prior_edge_seconds=prior_edge_seconds,
        )
        for m in leg_res["matched_stops"]:
            m["line_code"] = lc
            m["leg_index"] = leg_idx
            stitched_stops.append(m)
        for sk in leg_res["missing_stations"]:
            sk["leg_index"] = leg_idx
            sk["line_code"] = lc
            stitched_missing.append(sk)
        legs_summary.append({
            "leg_index": leg_idx,
            "line_code": lc,
            "direction": leg_res["direction"],
            "stops": len(leg_res["matched_stops"]),
        })
        total_score += float(leg_res.get("total_score", 0.0))
        prev_hint = out_bound.get("to_line") if out_bound else None
        if out_bound is not None:
            transfers_summary.append({
                "after_leg": leg_idx,
                "from_line": lc,
                "to_line": out_bound.get("to_line"),
                "via_station": out_bound.get("via_station"),
                "walk_steps": out_bound["walk_steps"],
                "duration_s": out_bound["duration_s"],
                "split_ns": out_bound["split_ns"],
            })

    return {
        "algorithm_version": "hmm_multiline_v1.0.0",
        "line_code": "->".join(l["line_code"] for l in legs_summary),
        "direction": "multi",
        "legs": legs_summary,
        "transfers": transfers_summary,
        "matched_stops": stitched_stops,
        "missing_stations": stitched_missing,
        "total_score": round(total_score, 2),
    }
