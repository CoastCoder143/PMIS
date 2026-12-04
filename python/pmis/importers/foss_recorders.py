"""Importers for Day-1 FOSS mobile recorders (phyphox CSV/ZIP and standard GPX)."""

from __future__ import annotations

import csv
import datetime as dt
import io
import xml.etree.ElementTree as ET
import zipfile
from pathlib import Path
from typing import Any

from pmis.db.store import PmisStore


def _parse_iso_to_ms(iso_str: str) -> int:
    s = iso_str.strip()
    if s.endswith("Z"):
        s = s[:-1] + "+00:00"
    parsed = dt.datetime.fromisoformat(s)
    if parsed.tzinfo is None:
        parsed = parsed.replace(tzinfo=dt.timezone.utc)
    return int(parsed.timestamp() * 1000)


def import_gpx_to_journey(
    store: PmisStore,
    gpx_path: str | Path,
    journey_id: str,
    device_id: str = "foss_gpx_device",
    line_code: str | None = None,
) -> int:
    """Import a GPX track (e.g. from GPSTest / OpenTracks) into PMIS SQLite."""
    tree = ET.parse(gpx_path)
    root = tree.getroot()
    ns = {"gpx": "http://www.topografix.com/GPX/1/1"}
    pts = root.findall(".//gpx:trkpt", ns)
    if not pts:
        pts = root.findall(".//trkpt")

    locs: list[dict[str, Any]] = []
    base_utc_ms = None
    for idx, pt in enumerate(pts):
        lat = float(pt.attrib["lat"])
        lon = float(pt.attrib["lon"])
        time_el = pt.find("gpx:time", ns)
        if time_el is None:
            time_el = pt.find("time")
        ele_el = pt.find("gpx:ele", ns)
        if ele_el is None:
            ele_el = pt.find("ele")
        utc_ms = _parse_iso_to_ms(time_el.text) if time_el is not None and time_el.text else (1764720000000 + idx * 1000)
        if base_utc_ms is None:
            base_utc_ms = utc_ms
        elapsed_ns = (utc_ms - base_utc_ms) * 1_000_000 + 1_000_000_000
        locs.append(
            {
                "utc_epoch_ms": utc_ms,
                "elapsed_realtime_ns": elapsed_ns,
                "latitude": lat,
                "longitude": lon,
                "altitude_m": float(ele_el.text) if ele_el is not None and ele_el.text else None,
                "accuracy_m": 15.0,
                "provider": "gps_imported_gpx",
                "is_fresh": True,
                "is_gnss_available": True,
            }
        )

    if not locs:
        raise ValueError(f"No trackpoints found in GPX: {gpx_path}")

    store.register_device(device_id=device_id, manufacturer="Imported", model="FOSS GPX")
    store.create_journey(
        journey_id=journey_id,
        device_id=device_id,
        line_code=line_code,
        mode="imported",
        status="completed",
        start_utc_ms=locs[0]["utc_epoch_ms"],
        start_elapsed_ns=locs[0]["elapsed_realtime_ns"],
        notes=f"Imported from GPX {Path(gpx_path).name}",
    )
    store.complete_journey(journey_id, locs[-1]["utc_epoch_ms"], locs[-1]["elapsed_realtime_ns"])
    return store.add_location_observations(journey_id, locs)


def import_phyphox_zip_to_journey(
    store: PmisStore,
    zip_path: str | Path,
    journey_id: str,
    device_id: str = "foss_phyphox_device",
    line_code: str | None = None,
    start_utc_ms: int = 1764720000000,
) -> tuple[int, int]:
    """Import a phyphox CSV-in-ZIP export (Location.csv and/or Accelerometer.csv)."""
    locs: list[dict[str, Any]] = []
    motions: list[dict[str, Any]] = []

    with zipfile.ZipFile(zip_path) as zf:
        names = {Path(n).name.lower(): n for n in zf.namelist()}
        if "location.csv" in names:
            text = zf.read(names["location.csv"]).decode("utf-8", errors="replace")
            reader = csv.DictReader(io.StringIO(text))
            for row in reader:
                t_key = next((k for k in row if "time" in k.lower()), None)
                lat_key = next((k for k in row if "latitude" in k.lower()), None)
                lon_key = next((k for k in row if "longitude" in k.lower()), None)
                if not (t_key and lat_key and lon_key):
                    continue
                t_s = float(row[t_key])
                spd_key = next((k for k in row if "velocity" in k.lower() or "speed" in k.lower()), None)
                acc_key = next((k for k in row if "horizontal accuracy" in k.lower() or "accuracy" in k.lower()), None)
                locs.append(
                    {
                        "utc_epoch_ms": start_utc_ms + int(round(t_s * 1000)),
                        "elapsed_realtime_ns": 1_000_000_000 + int(round(t_s * 1e9)),
                        "latitude": float(row[lat_key]),
                        "longitude": float(row[lon_key]),
                        "speed_mps": float(row[spd_key]) if spd_key and row[spd_key] else None,
                        "accuracy_m": float(row[acc_key]) if acc_key and row[acc_key] else 15.0,
                        "provider": "gps_phyphox",
                        "is_fresh": True,
                        "is_gnss_available": True,
                    }
                )
        acc_file = next((names[k] for k in names if "accelerometer" in k or "raw data" in k), None)
        if acc_file:
            text = zf.read(acc_file).decode("utf-8", errors="replace")
            reader = csv.DictReader(io.StringIO(text))
            for row in reader:
                t_key = next((k for k in row if "time" in k.lower()), None)
                x_key = next((k for k in row if "x" in k.lower()), None)
                y_key = next((k for k in row if "y" in k.lower()), None)
                z_key = next((k for k in row if "z" in k.lower()), None)
                if not (t_key and x_key and y_key and z_key):
                    continue
                t_s = float(row[t_key])
                motions.append(
                    {
                        "sensor_type": "accelerometer",
                        "utc_epoch_ms": start_utc_ms + int(round(t_s * 1000)),
                        "elapsed_realtime_ns": 1_000_000_000 + int(round(t_s * 1e9)),
                        "x": float(row[x_key]),
                        "y": float(row[y_key]),
                        "z": float(row[z_key]),
                    }
                )

    all_e = [l["elapsed_realtime_ns"] for l in locs] + [m["elapsed_realtime_ns"] for m in motions]
    all_u = [l["utc_epoch_ms"] for l in locs] + [m["utc_epoch_ms"] for m in motions]
    if not all_e:
        raise ValueError(f"No usable Location.csv or Accelerometer.csv data in {zip_path}")

    store.register_device(device_id=device_id, manufacturer="Imported", model="FOSS phyphox")
    store.create_journey(
        journey_id=journey_id,
        device_id=device_id,
        line_code=line_code,
        mode="imported",
        status="completed",
        start_utc_ms=min(all_u),
        start_elapsed_ns=min(all_e),
        notes=f"Imported from phyphox {Path(zip_path).name}",
    )
    store.complete_journey(journey_id, max(all_u), max(all_e))
    n_loc = store.add_location_observations(journey_id, locs) if locs else 0
    n_mot = store.add_motion_observations(journey_id, motions) if motions else 0
    return n_loc, n_mot
