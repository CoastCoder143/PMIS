"""Statistical travel time analysis across accumulated journeys (always reporting sample size n)."""

from __future__ import annotations

import datetime as dt
import math
from collections import defaultdict
from typing import Any
from zoneinfo import ZoneInfo

import numpy as np

SGT = ZoneInfo("Asia/Singapore")


def is_singapore_peak_hour(utc_epoch_ms: int) -> bool:
    """Standard Singapore weekday morning (07:30-09:30) or evening (17:30-19:30) peak window."""
    local_dt = dt.datetime.fromtimestamp(utc_epoch_ms / 1000.0, tz=dt.timezone.utc).astimezone(SGT)
    if local_dt.weekday() >= 5:
        return False
    hm = local_dt.hour * 60 + local_dt.minute
    return (7 * 60 + 30 <= hm <= 9 * 60 + 30) or (17 * 60 + 30 <= hm <= 19 * 60 + 30)


def summarize_distribution(values: list[float]) -> dict[str, Any]:
    """Descriptive statistics with explicit sample size and low-sample warning."""
    n = len(values)
    if n == 0:
        return {"n": 0, "low_sample_warning": True}
    arr = np.asarray(values, dtype=float)
    q25, q50, q75, q90, q95, q99 = np.percentile(arr, [25, 50, 75, 90, 95, 99])
    std_val = float(np.std(arr, ddof=1)) if n > 1 else 0.0
    return {
        "n": n,
        "low_sample_warning": n < 5,
        "mean": round(float(np.mean(arr)), 3),
        "median": round(float(q50), 3),
        "std": round(std_val, 3),
        "min": round(float(np.min(arr)), 3),
        "max": round(float(np.max(arr)), 3),
        "iqr": round(float(q75 - q25), 3),
        "p90": round(float(q90), 3),
        "p95": round(float(q95), 3),
        "p99": round(float(q99), 3),
        "ci95_halfwidth": round(1.96 * std_val / math.sqrt(n), 3) if n >= 2 else None,
    }


def summarize_segment_corpus(
    segments: list[dict[str, Any]],
    metric_key: str = "passage_to_passage_s",
) -> dict[str, Any]:
    """Aggregate segment travel times by directional station pair and peak/off-peak."""
    grouped: dict[tuple[str, str], list[float]] = defaultdict(list)
    peak_vals: list[float] = []
    offpeak_vals: list[float] = []
    unexpected_count = 0

    for seg in segments:
        val = seg.get(metric_key)
        if val is None:
            continue
        fval = float(val)
        grouped[(seg["from_station_id"], seg["to_station_id"])].append(fval)
        if seg.get("unexpected_stop_s", 0.0) and float(seg["unexpected_stop_s"]) > 0.0:
            unexpected_count += 1
        if seg.get("start_utc_ms") is not None:
            if is_singapore_peak_hour(int(seg["start_utc_ms"])):
                peak_vals.append(fval)
            else:
                offpeak_vals.append(fval)

    by_pair = {
        f"{k[0]}->{k[1]}": summarize_distribution(v)
        for k, v in sorted(grouped.items())
    }
    return {
        "metric": metric_key,
        "total_observations": sum(len(v) for v in grouped.values()),
        "unexpected_stop_segment_count": unexpected_count,
        "by_segment": by_pair,
        "peak": summarize_distribution(peak_vals),
        "off_peak": summarize_distribution(offpeak_vals),
    }
