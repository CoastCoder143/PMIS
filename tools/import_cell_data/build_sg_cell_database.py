#!/usr/bin/env python3
"""Stream-filter OpenCelliD (2026-10-06, CC BY-SA 4.0) to Singapore (MCC 525) offline lookup assets."""

from __future__ import annotations

import csv
import datetime as dt
import gzip
import io
import json
import math
import urllib.request
from collections import Counter
from pathlib import Path

REPO_ROOT = Path(__file__).resolve().parents[2]
PROCESSED_DIR = REPO_ROOT / "data" / "processed"
ANDROID_ASSETS_DIR = REPO_ROOT / "android" / "app" / "src" / "main" / "assets"
MRT_JSON = PROCESSED_DIR / "mrt_network.json"

SOURCE_URL = "https://huggingface.co/datasets/yuiseki/opencellid/resolve/main/raw/2026-10-06/cell_towers.csv.gz"
SOURCE_SNAPSHOT_DATE = "2026-10-06"
ATTRIBUTION = (
    "Cell tower data from OpenCellID (https://opencellid.org), "
    "licensed under CC BY-SA 4.0 (https://creativecommons.org/licenses/by-sa/4.0/). "
    "Changes: filtered to Singapore (MCC 525, bounding box 1.15-1.50N, 103.55-104.15E) "
    "and packaged as a compact offline lookup CSV."
)


def haversine_m(lat1: float, lon1: float, lat2: float, lon2: float) -> float:
    r = 6371000.0
    p1, p2 = math.radians(lat1), math.radians(lat2)
    dp = math.radians(lat2 - lat1)
    dl = math.radians(lon2 - lon1)
    a = math.sin(dp / 2) ** 2 + math.cos(p1) * math.cos(p2) * math.sin(dl / 2) ** 2
    return 2.0 * r * math.atan2(math.sqrt(a), math.sqrt(1.0 - a))


def load_operational_mrt_stations() -> list[tuple[str, float, float]]:
    if not MRT_JSON.exists():
        return []
    data = json.loads(MRT_JSON.read_text(encoding="utf-8"))
    return [
        (s["station_id"], float(s["latitude"]), float(s["longitude"]))
        for s in data["stations"]
        if s.get("operational_status") == "operational"
    ]


def build_sg_cells(url: str = SOURCE_URL) -> dict:
    PROCESSED_DIR.mkdir(parents=True, exist_ok=True)
    ANDROID_ASSETS_DIR.mkdir(parents=True, exist_ok=True)
    stations = load_operational_mrt_stations()

    req = urllib.request.Request(url, headers={"User-Agent": "PMIS/0.6.0 (offline MRT research)"})
    rows: list[list[str]] = []
    by_radio: Counter[str] = Counter()
    by_mnc: Counter[str] = Counter()
    total_scanned = 0
    near_mrt_500m = 0

    with urllib.request.urlopen(req, timeout=180) as resp:
        with gzip.GzipFile(fileobj=resp) as gz:
            text_stream = io.TextIOWrapper(gz, encoding="utf-8", errors="ignore", newline="")
            reader = csv.reader(text_stream)
            header = next(reader, None)
            if not header:
                raise RuntimeError("Empty OpenCelliD CSV stream")
            # Expected columns: radio,mcc,net,area,cell,unit,lon,lat,range,samples,changeable,created,updated,averageSignal
            for rec in reader:
                total_scanned += 1
                if len(rec) < 10:
                    continue
                if rec[1] != "525":
                    continue
                radio = rec[0].strip().upper()
                mnc = rec[2].strip()
                area = rec[3].strip()
                cell = rec[4].strip()
                unit = rec[5].strip()
                try:
                    lon = float(rec[6])
                    lat = float(rec[7])
                    rng = int(float(rec[8])) if rec[8] else 500
                    samples = int(float(rec[9])) if rec[9] else 1
                except ValueError:
                    continue
                if not (1.15 <= lat <= 1.50 and 103.55 <= lon <= 104.15):
                    continue

                nearest_sid = ""
                nearest_d = 999999.0
                for sid, slat, slon in stations:
                    d = haversine_m(lat, lon, slat, slon)
                    if d < nearest_d:
                        nearest_d = d
                        nearest_sid = sid
                if nearest_d <= 500.0:
                    near_mrt_500m += 1

                rows.append([
                    radio,
                    mnc,
                    area,
                    cell,
                    unit,
                    f"{lat:.6f}",
                    f"{lon:.6f}",
                    str(rng),
                    str(samples),
                    nearest_sid,
                    str(int(round(nearest_d))),
                ])
                by_radio[radio] += 1
                by_mnc[mnc] += 1

    out_cols = ["radio", "mnc", "tac", "ci", "pci", "lat", "lon", "range_m", "samples", "nearest_mrt", "mrt_dist_m"]

    csv_path = PROCESSED_DIR / "sg_cell_towers_mcc525.csv"
    with csv_path.open("w", newline="", encoding="utf-8") as f:
        w = csv.writer(f)
        w.writerow(out_cols)
        w.writerows(rows)

    gz_asset_path = ANDROID_ASSETS_DIR / "sg_cell_towers_mcc525.csv.gz"
    with gzip.open(gz_asset_path, "wt", encoding="utf-8", newline="") as f:
        w = csv.writer(f)
        w.writerow(out_cols)
        w.writerows(rows)

    manifest = {
        "dataset_version": f"{SOURCE_SNAPSHOT_DATE}-opencellid-mcc525",
        "generated_at_utc": dt.datetime.now(dt.timezone.utc).isoformat(),
        "source_url": url,
        "snapshot_date": SOURCE_SNAPSHOT_DATE,
        "licence": "CC BY-SA 4.0",
        "attribution": ATTRIBUTION,
        "global_rows_scanned": total_scanned,
        "sg_towers_count": len(rows),
        "towers_within_500m_of_mrt": near_mrt_500m,
        "by_radio": dict(by_radio),
        "by_mnc": dict(by_mnc),
        "csv_bytes": csv_path.stat().st_size,
        "android_asset_gz_bytes": gz_asset_path.stat().st_size,
    }
    (PROCESSED_DIR / "sg_cell_towers_manifest.json").write_text(
        json.dumps(manifest, indent=2) + "\n", encoding="utf-8"
    )
    print(json.dumps(manifest, indent=2))
    return manifest


if __name__ == "__main__":
    build_sg_cells()
