"""Self-learning offline Wi-Fi BSSID + Cellular CellInfo MRT station fingerprinter.

Algorithm ID: radio_fp_v1.2.0 (mirrors Android Kotlin RadioStationFingerprinter.kt).
"""

from __future__ import annotations

from collections import defaultdict
from typing import Any

ALGORITHM_VERSION = "radio_fp_v1.2.0"

HOTSPOT_SSID_KEYWORDS = (
    "iphone",
    "galaxy",
    "pixel",
    "androidap",
    "androidshare",
    "redmi",
    "oneplus",
    "hotspot",
    "poco",
    "xiaomi",
    "oppo",
    "vivo",
    "realme",
    "ipad",
    "huawei",
    "honor",
    "nothing phone",
    "carplay",
    "direct-",
)

DASHCAM_SSID_KEYWORDS = (
    "blackvue",
    "z380pro",
    "70mai",
    "ddpai",
    "thinkware",
    "iroad",
    "viofo",
    "marbella",
    "garmin dash",
    "dashcam",
    "nextbase",
    "transcend_dp",
)

FIXED_INFRA_SSID_KEYWORDS = (
    "wireless@sgx",
    "wireless@sg",
    "smrt",
    "sbs transit",
    "sbst",
    "lta",
    "mrt",
)


def canonical_cell_key(obs: dict[str, Any]) -> str | None:
    radio = obs.get("radio_type") or "LTE"
    mcc = obs.get("mcc") or "000"
    mnc = obs.get("mnc") or "00"
    ci = obs.get("ci")
    pci = obs.get("pci")
    earfcn = obs.get("earfcn")
    if ci is not None:
        return f"{radio}:{mcc}:{mnc}:ci={ci}"
    if pci is not None and earfcn is not None:
        return f"{radio}:{mcc}:{mnc}:pci={pci}:earfcn={earfcn}"
    if pci is not None:
        return f"{radio}:{mcc}:{mnc}:pci={pci}"
    return None


def is_locally_administered_mac(bssid: str | None) -> bool:
    if not bssid:
        return False
    try:
        first_byte = int(str(bssid).strip().split(":", 1)[0], 16)
        return (first_byte & 0x02) != 0
    except ValueError:
        return False


def is_likely_hotspot_ssid(ssid: str | None) -> bool:
    if not ssid:
        return False
    low = ssid.lower()
    return any(k in low for k in HOTSPOT_SSID_KEYWORDS)


def is_likely_dashcam_ssid(ssid: str | None) -> bool:
    if not ssid:
        return False
    low = ssid.lower()
    return any(k in low for k in DASHCAM_SSID_KEYWORDS)


def is_fixed_infrastructure_ssid(ssid: str | None) -> bool:
    if not ssid:
        return False
    low = ssid.lower()
    return any(k in low for k in FIXED_INFRA_SSID_KEYWORDS)


def is_excluded_wifi_ap(bssid: str | None, ssid: str | None) -> bool:
    return (
        not bssid
        or is_locally_administered_mac(bssid)
        or is_likely_hotspot_ssid(ssid)
        or is_likely_dashcam_ssid(ssid)
    )


def build_station_fingerprints(
    anchored_wifi: list[tuple[str, list[dict[str, Any]]]],
    anchored_cell: list[tuple[str, list[dict[str, Any]]]],
    min_wifi_rssi_dbm: int = -88,
) -> dict[str, Any]:
    """Build stationary Wi-Fi & Cell fingerprints from (station_id, observations) anchors.

    Automatically flags any Wi-Fi BSSID observed across >= 2 distinct stations as a moving hotspot.
    """
    wifi_acc: dict[tuple[str, str], dict[str, Any]] = {}
    bssid_stations: dict[str, set[str]] = defaultdict(set)

    for station_id, obs_list in anchored_wifi:
        by_bssid: dict[str, list[dict[str, Any]]] = defaultdict(list)
        for o in obs_list:
            if int(o["rssi_dbm"]) < min_wifi_rssi_dbm:
                continue
            if is_excluded_wifi_ap(o.get("bssid"), o.get("ssid")):
                continue
            by_bssid[str(o["bssid"]).lower()].append(o)
        for bssid, rows in by_bssid.items():
            bssid_stations[bssid].add(station_id)
            avg_r = sum(int(r["rssi_dbm"]) for r in rows) / len(rows)
            max_r = max(int(r["rssi_dbm"]) for r in rows)
            ssid = next((r.get("ssid") for r in rows if r.get("ssid")), None)
            key = (bssid, station_id)
            if key not in wifi_acc:
                wifi_acc[key] = {
                    "bssid": bssid,
                    "station_id": station_id,
                    "ssid": ssid,
                    "sample_count": 1,
                    "avg_rssi_dbm": avg_r,
                    "max_rssi_dbm": max_r,
                }
            else:
                cur = wifi_acc[key]
                n = cur["sample_count"] + 1
                cur["avg_rssi_dbm"] = (cur["avg_rssi_dbm"] * cur["sample_count"] + avg_r) / n
                cur["max_rssi_dbm"] = max(cur["max_rssi_dbm"], max_r)
                cur["sample_count"] = n

    wifi_fps: list[dict[str, Any]] = []
    for (bssid, _sid), rec in wifi_acc.items():
        rec["is_mobile_hotspot"] = len(bssid_stations[bssid]) >= 2
        wifi_fps.append(rec)

    cell_acc: dict[tuple[str, str], dict[str, Any]] = {}
    for station_id, obs_list in anchored_cell:
        by_ck: dict[str, list[dict[str, Any]]] = defaultdict(list)
        for o in obs_list:
            ck = canonical_cell_key(o)
            if ck:
                by_ck[ck].append(o)
        for ck, rows in by_ck.items():
            vals = [int(r["rsrp_dbm"] if r.get("rsrp_dbm") is not None else r.get("rssi_dbm", -110)) for r in rows]
            avg_r = sum(vals) / len(vals)
            max_r = max(vals)
            key = (ck, station_id)
            if key not in cell_acc:
                cell_acc[key] = {
                    "cell_key": ck,
                    "station_id": station_id,
                    "radio_type": rows[0].get("radio_type", "LTE"),
                    "sample_count": 1,
                    "avg_rsrp_dbm": avg_r,
                    "max_rsrp_dbm": max_r,
                }
            else:
                cur = cell_acc[key]
                n = cur["sample_count"] + 1
                cur["avg_rsrp_dbm"] = (cur["avg_rsrp_dbm"] * cur["sample_count"] + avg_r) / n
                cur["max_rsrp_dbm"] = max(cur["max_rsrp_dbm"], max_r)
                cur["sample_count"] = n

    return {
        "algorithm_version": ALGORITHM_VERSION,
        "wifi_fingerprints": wifi_fps,
        "cell_fingerprints": list(cell_acc.values()),
    }


def match_radio_snapshot(
    wifi_obs: list[dict[str, Any]],
    cell_obs: list[dict[str, Any]],
    wifi_fingerprints: list[dict[str, Any]],
    cell_fingerprints: list[dict[str, Any]],
    adjacent_station_ids: set[str] | None = None,
    is_imu_stopped: bool = False,
) -> dict[str, Any] | None:
    """Match a live Wi-Fi + Cellular scan snapshot against learned station fingerprints."""
    wifi_idx: dict[str, list[dict[str, Any]]] = defaultdict(list)
    hotspot_bssids: set[str] = set()
    for fp in wifi_fingerprints:
        b = str(fp["bssid"]).lower()
        if fp.get("is_mobile_hotspot"):
            hotspot_bssids.add(b)
        wifi_idx[b].append(fp)

    cell_idx: dict[str, list[dict[str, Any]]] = defaultdict(list)
    for fp in cell_fingerprints:
        cell_idx[fp["cell_key"]].append(fp)

    wifi_scores: dict[str, float] = defaultdict(float)
    wifi_counts: dict[str, int] = defaultdict(int)
    seen_bssids: set[str] = set()
    for o in wifi_obs:
        b = str(o["bssid"]).lower()
        if b in seen_bssids or b in hotspot_bssids or is_excluded_wifi_ap(b, o.get("ssid")):
            continue
        seen_bssids.add(b)
        fps = wifi_idx.get(b)
        if not fps or len(fps) > 1:
            continue
        fp = fps[0]
        rssi = int(o["rssi_dbm"])
        rssi_bonus = max(0, min(45, rssi + 95)) / 45.0
        diff_pen = min(0.45, abs(rssi - float(fp["avg_rssi_dbm"])) / 30.0)
        sample_boost = 1.15 if int(fp.get("sample_count", 1)) >= 2 else 1.0
        infra_boost = (
            1.35
            if is_fixed_infrastructure_ssid(o.get("ssid")) or is_fixed_infrastructure_ssid(fp.get("ssid"))
            else 1.0
        )
        score = max(0.25, (0.65 + 0.85 * rssi_bonus) - diff_pen) * sample_boost * infra_boost
        wifi_scores[fp["station_id"]] += score
        wifi_counts[fp["station_id"]] += 1

    cell_scores: dict[str, float] = defaultdict(float)
    cell_counts: dict[str, int] = defaultdict(int)
    seen_cells: set[str] = set()
    for o in cell_obs:
        ck = canonical_cell_key(o)
        if not ck or ck in seen_cells:
            continue
        seen_cells.add(ck)
        fps = cell_idx.get(ck)
        if not fps:
            continue
        spec = 1.0 / len(fps)
        rsrp = float(o["rsrp_dbm"] if o.get("rsrp_dbm") is not None else o.get("rssi_dbm", -110))
        reg_boost = 1.15 if o.get("is_registered") else 0.85
        for fp in fps:
            diff_pen = min(0.50, abs(rsrp - float(fp["avg_rsrp_dbm"])) / 35.0)
            cscore = max(0.15, (1.20 * spec) - 0.4 * diff_pen) * reg_boost
            cell_scores[fp["station_id"]] += cscore
            cell_counts[fp["station_id"]] += 1

    all_sids = set(wifi_scores.keys()) | set(cell_scores.keys())
    if not all_sids:
        return None

    adj = adjacent_station_ids or set()
    ranked: list[tuple[float, str]] = []
    for sid in all_sids:
        tot = wifi_scores[sid] + cell_scores[sid]
        if sid in adj:
            tot *= 1.15
        if is_imu_stopped:
            tot *= 1.10
        ranked.append((tot, sid))
    ranked.sort(reverse=True)
    best_total, winner = ranked[0]
    second_total = ranked[1][0] if len(ranked) > 1 else 0.0
    w_cnt = wifi_counts[winner]
    c_cnt = cell_counts[winner]

    ok = False
    if w_cnt >= 1 and c_cnt >= 1:
        ok = best_total >= 1.4
    elif w_cnt >= 2:
        ok = best_total >= 1.6
    elif w_cnt == 1:
        matched = [
            o
            for o in wifi_obs
            if str(o["bssid"]).lower() not in hotspot_bssids
            and any(fp["station_id"] == winner and int(fp.get("sample_count", 1)) >= 2 for fp in wifi_idx.get(str(o["bssid"]).lower(), []))
        ]
        ok = bool(matched and max(int(o["rssi_dbm"]) for o in matched) >= -72 and best_total >= 1.25)
    elif c_cnt >= 1:
        ok = best_total >= 1.8 and (second_total <= 0.01 or best_total / second_total >= 1.35)

    if not ok:
        return None
    return {
        "algorithm_version": ALGORITHM_VERSION,
        "station_id": winner,
        "score": round(best_total, 3),
        "wifi_matched_aps": w_cnt,
        "cell_matched_towers": c_cnt,
    }
