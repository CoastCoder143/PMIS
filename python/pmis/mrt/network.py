"""Offline Singapore MRT network graph & geospatial helpers."""

from __future__ import annotations

import json
import math
import sqlite3
from collections import defaultdict
from dataclasses import dataclass
from pathlib import Path
from typing import Any

try:
    from pyproj import Geod
except ImportError:
    Geod = None  # type: ignore[assignment,misc]

EARTH_RADIUS_M = 6371008.8
GEOD = Geod(ellps="WGS84") if Geod is not None else None


def haversine_m(lat1: float, lon1: float, lat2: float, lon2: float) -> float:
    """Fast spherical Haversine distance in metres."""
    phi1 = math.radians(lat1)
    phi2 = math.radians(lat2)
    dphi = math.radians(lat2 - lat1)
    dlam = math.radians(lon2 - lon1)
    a = math.sin(dphi / 2.0) ** 2 + math.cos(phi1) * math.cos(phi2) * math.sin(dlam / 2.0) ** 2
    return 2.0 * EARTH_RADIUS_M * math.asin(min(1.0, math.sqrt(a)))


def geodesic_m(lat1: float, lon1: float, lat2: float, lon2: float) -> float:
    """WGS84 ellipsoidal geodesic distance in metres (falls back to Haversine when pyproj absent)."""
    if GEOD is None:
        return haversine_m(lat1, lon1, lat2, lon2)
    _, _, dist = GEOD.inv(lon1, lat1, lon2, lat2)
    return float(dist)


def cpa_passage_fraction(
    lat1: float,
    lon1: float,
    lat2: float,
    lon2: float,
    stn_lat: float,
    stn_lon: float,
) -> tuple[float, float]:
    """Return (t_fraction in [0, 1], closest_distance_m) along local tangent plane segment p1->p2."""
    cos_lat = math.cos(math.radians(stn_lat))
    m_per_deg_lat = 111132.92
    m_per_deg_lon = 111412.84 * cos_lat
    x1 = (lon1 - stn_lon) * m_per_deg_lon
    y1 = (lat1 - stn_lat) * m_per_deg_lat
    x2 = (lon2 - stn_lon) * m_per_deg_lon
    y2 = (lat2 - stn_lat) * m_per_deg_lat
    dx = x2 - x1
    dy = y2 - y1
    denom = dx * dx + dy * dy
    if denom < 1e-6:
        return 0.5, math.hypot(x1, y1)
    t = -(x1 * dx + y1 * dy) / denom
    t_clamped = max(0.0, min(1.0, t))
    cx = x1 + t_clamped * dx
    cy = y1 + t_clamped * dy
    return t_clamped, math.hypot(cx, cy)


@dataclass(frozen=True)
class MrtStation:
    station_id: str
    station_name: str
    station_codes: str
    latitude: float
    longitude: float
    elevation_type: str
    operational_status: str
    is_interchange: bool
    footprint_area_m2: float | None = None


@dataclass(frozen=True)
class MrtEdge:
    line_code: str
    branch_name: str
    direction: str
    from_station_id: str
    to_station_id: str
    distance_m: float
    bearing_deg: float


class MrtNetwork:
    """In-memory graph of operational Singapore MRT lines, stations, and directional edges."""

    def __init__(
        self,
        lines: dict[str, dict[str, Any]],
        stations: dict[str, MrtStation],
        edges: list[MrtEdge],
        memberships: list[dict[str, Any]],
    ) -> None:
        self.lines = lines
        self.stations = stations
        self.edges = edges
        self.memberships = memberships

        self._adj: dict[tuple[str, str], list[MrtEdge]] = defaultdict(list)
        self._line_stations: dict[str, list[str]] = defaultdict(list)
        self._edge_lookup: dict[tuple[str, str, str], MrtEdge] = {}

        for e in edges:
            self._adj[(e.line_code, e.from_station_id)].append(e)
            self._edge_lookup[(e.line_code, e.from_station_id, e.to_station_id)] = e

        seen_ls: dict[str, set[str]] = defaultdict(set)
        for m in memberships:
            if m.get("branch_name") == "non_operational":
                continue
            lcode = m["line_code"]
            sid = m["station_id"]
            if sid not in seen_ls[lcode] and sid in self.stations and self.stations[sid].operational_status == "operational":
                seen_ls[lcode].add(sid)
                self._line_stations[lcode].append(sid)

    @classmethod
    def from_json(cls, path: str | Path) -> "MrtNetwork":
        data = json.loads(Path(path).read_text(encoding="utf-8"))
        lines = {l["line_code"]: l for l in data["lines"]}
        stations = {
            s["station_id"]: MrtStation(
                station_id=s["station_id"],
                station_name=s["station_name"],
                station_codes=s["station_codes"],
                latitude=float(s["latitude"]),
                longitude=float(s["longitude"]),
                elevation_type=s["elevation_type"],
                operational_status=s["operational_status"],
                is_interchange=bool(s["is_interchange"]),
                footprint_area_m2=s.get("footprint_area_m2"),
            )
            for s in data["stations"]
        }
        edges = [
            MrtEdge(
                line_code=e["line_code"],
                branch_name=e["branch_name"],
                direction=e["direction"],
                from_station_id=e["from_station_id"],
                to_station_id=e["to_station_id"],
                distance_m=float(e["distance_m"]),
                bearing_deg=float(e["bearing_deg"]),
            )
            for e in data["edges"]
        ]
        return cls(lines=lines, stations=stations, edges=edges, memberships=data["memberships"])

    @classmethod
    def from_sqlite(cls, path: str | Path) -> "MrtNetwork":
        conn = sqlite3.connect(path)
        conn.row_factory = sqlite3.Row
        try:
            lines = {r["line_code"]: dict(r) for r in conn.execute("SELECT * FROM mrt_lines").fetchall()}
            stations = {
                r["station_id"]: MrtStation(
                    station_id=r["station_id"],
                    station_name=r["station_name"],
                    station_codes=r["station_codes"],
                    latitude=float(r["latitude"]),
                    longitude=float(r["longitude"]),
                    elevation_type=r["elevation_type"],
                    operational_status=r["operational_status"],
                    is_interchange=bool(r["is_interchange"]),
                    footprint_area_m2=r["footprint_area_m2"],
                )
                for r in conn.execute("SELECT * FROM mrt_stations").fetchall()
            }
            edges = [
                MrtEdge(
                    line_code=r["line_code"],
                    branch_name=r["branch_name"],
                    direction=r["direction"],
                    from_station_id=r["from_station_id"],
                    to_station_id=r["to_station_id"],
                    distance_m=float(r["distance_m"]),
                    bearing_deg=float(r["bearing_deg"]),
                )
                for r in conn.execute("SELECT * FROM mrt_network_edges").fetchall()
            ]
            memberships = [dict(r) for r in conn.execute("SELECT * FROM mrt_station_line_membership").fetchall()]
        finally:
            conn.close()
        return cls(lines=lines, stations=stations, edges=edges, memberships=memberships)

    def operational_stations_on_line(self, line_code: str) -> list[MrtStation]:
        return [self.stations[sid] for sid in self._line_stations.get(line_code, [])]

    def outgoing_edges(self, line_code: str, station_id: str, direction: str | None = None) -> list[MrtEdge]:
        edges = self._adj.get((line_code, station_id), [])
        if direction:
            return [e for e in edges if e.direction == direction]
        return list(edges)

    def get_edge(self, line_code: str, from_station_id: str, to_station_id: str) -> MrtEdge | None:
        return self._edge_lookup.get((line_code, from_station_id, to_station_id))

    def nearest_stations(
        self,
        lat: float,
        lon: float,
        line_code: str | None = None,
        limit: int = 3,
    ) -> list[tuple[MrtStation, float]]:
        pool = (
            self.operational_stations_on_line(line_code)
            if line_code
            else [s for s in self.stations.values() if s.operational_status == "operational"]
        )
        scored = [(stn, haversine_m(lat, lon, stn.latitude, stn.longitude)) for stn in pool]
        scored.sort(key=lambda x: x[1])
        return scored[:limit]

    def shortest_line_path(
        self,
        line_code: str,
        start_station_id: str,
        end_station_id: str,
        direction: str | None = None,
    ) -> list[str] | None:
        """BFS path along operational edges of a line (handles branches and CCL loop)."""
        if start_station_id == end_station_id:
            return [start_station_id]
        queue: list[list[str]] = [[start_station_id]]
        visited = {start_station_id}
        while queue:
            path = queue.pop(0)
            curr = path[-1]
            for edge in self.outgoing_edges(line_code, curr, direction=direction):
                nxt = edge.to_station_id
                if nxt == end_station_id:
                    return path + [nxt]
                if nxt not in visited:
                    visited.add(nxt)
                    queue.append(path + [nxt])
        return None
