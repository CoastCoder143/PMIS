"""Journey metric computation using strict monotonic elapsed_realtime_ns deltas."""

from __future__ import annotations

from collections import OrderedDict
from typing import Any

from pmis.mrt.network import MrtNetwork


def _ns_to_s(start_ns: int | None, end_ns: int | None) -> float | None:
    if start_ns is None or end_ns is None:
        return None
    if end_ns < start_ns:
        return None
    return round((int(end_ns) - int(start_ns)) / 1e9, 3)


def compute_journey_metrics(
    journey: dict[str, Any],
    events: list[dict[str, Any]],
    network: MrtNetwork | None = None,
) -> dict[str, Any]:
    """Compute all 12 Section 13 metrics without fabricating missing timestamps."""
    total_recorded_s = _ns_to_s(journey.get("start_elapsed_ns"), journey.get("end_elapsed_ns"))

    # Group events per station in chronological visit order
    station_records: OrderedDict[str, dict[str, Any]] = OrderedDict()
    unexpected_stops: list[dict[str, Any]] = []
    missing_stations: set[str] = set()

    for ev in sorted(events, key=lambda e: int(e["event_elapsed_ns"])):
        etype = ev["event_type"]
        sid = ev.get("station_id")
        if etype == "unexpected_stop":
            unexpected_stops.append(ev)
            continue
        if etype == "missing_station" and sid:
            missing_stations.add(sid)
            continue
        if not sid:
            continue
        rec = station_records.setdefault(
            sid,
            {
                "station_id": sid,
                "arrival_ns": None,
                "departure_ns": None,
                "passage_ns": None,
                "dwell_s": None,
                "pass_through": False,
            },
        )
        t_ns = int(ev["event_elapsed_ns"])
        if etype == "station_arrival" and rec["arrival_ns"] is None:
            rec["arrival_ns"] = t_ns
        elif etype == "station_departure":
            rec["departure_ns"] = t_ns
        elif etype == "coordinate_passage" and rec["passage_ns"] is None:
            rec["passage_ns"] = t_ns
        elif etype == "station_pass_through":
            rec["pass_through"] = True
            if rec["passage_ns"] is None:
                rec["passage_ns"] = t_ns

    for rec in station_records.values():
        rec["dwell_s"] = _ns_to_s(rec["arrival_ns"], rec["departure_ns"])

    ordered = list(station_records.values())
    segments: list[dict[str, Any]] = []
    for a, b in zip(ordered[:-1], ordered[1:]):
        a_end = a["departure_ns"] or a["arrival_ns"] or a["passage_ns"]
        b_start = b["arrival_ns"] or b["departure_ns"] or b["passage_ns"]
        unexp_in_seg = 0.0
        if a_end is not None and b_start is not None:
            for us in unexpected_stops:
                u_ns = int(us["event_elapsed_ns"])
                if a_end <= u_ns <= b_start:
                    ev_json = us.get("supporting_evidence") or us.get("supporting_evidence_json")
                    if isinstance(ev_json, str):
                        import json
                        ev_json = json.loads(ev_json)
                    if isinstance(ev_json, dict) and ev_json.get("duration_s") is not None:
                        unexp_in_seg += float(ev_json["duration_s"])

        segments.append(
            {
                "from_station_id": a["station_id"],
                "to_station_id": b["station_id"],
                "segment_running_s": _ns_to_s(a["departure_ns"], b["arrival_ns"]),
                "arrival_to_arrival_s": _ns_to_s(a["arrival_ns"], b["arrival_ns"]),
                "departure_to_departure_s": _ns_to_s(a["departure_ns"], b["departure_ns"]),
                "passage_to_passage_s": _ns_to_s(a["passage_ns"], b["passage_ns"]),
                "unexpected_stop_s": round(unexp_in_seg, 3),
            }
        )

    # In-train journey time: first departure to final arrival (None if missing)
    in_train_s = None
    if len(ordered) >= 2:
        in_train_s = _ns_to_s(ordered[0]["departure_ns"], ordered[-1]["arrival_ns"])

    unexpected_stop_total_s = 0.0
    for us in unexpected_stops:
        ev_json = us.get("supporting_evidence") or us.get("supporting_evidence_json")
        if isinstance(ev_json, str):
            import json
            ev_json = json.loads(ev_json)
        if isinstance(ev_json, dict) and ev_json.get("duration_s") is not None:
            unexpected_stop_total_s += float(ev_json["duration_s"])

    detected_count = len(ordered)
    expected_count: int | None = None
    coverage: float | None = None
    if network is not None and journey.get("line_code") and len(ordered) >= 2:
        path = network.shortest_line_path(
            journey["line_code"],
            ordered[0]["station_id"],
            ordered[-1]["station_id"],
        )
        if path:
            expected_count = len(path)
            coverage = round(detected_count / expected_count, 4) if expected_count > 0 else None
    elif missing_stations:
        expected_count = detected_count + len(missing_stations)
        coverage = round(detected_count / expected_count, 4)

    return {
        "stations": ordered,
        "segments": segments,
        "summary": {
            "total_recorded_s": total_recorded_s,
            "in_train_s": in_train_s,
            "expected_stations_count": expected_count,
            "detected_stations_count": detected_count,
            "detection_coverage": coverage,
            "unexpected_stop_total_s": round(unexpected_stop_total_s, 3),
        },
    }
