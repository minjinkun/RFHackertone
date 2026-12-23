"""A v1 windows from measured dBm cells. See README for the aggregation definitions."""

import json
from collections import Counter
from datetime import UTC, datetime, timedelta

import numpy as np

from .sources import CAPTURES, digest, second_blocks


def timestamp(origin, second):
    return (
        (origin + timedelta(seconds=second))
        .isoformat(timespec="milliseconds")
        .replace("+00:00", "Z")
    )


def encode(value):
    return json.dumps(value, allow_nan=False, ensure_ascii=False, separators=(",", ":"))


def extract(cells, times, split, threshold):
    return summarize(cells, times, split, cells > threshold)


def summarize(cells, times, split, occupied):
    """Power on the measured FFT grid, activity on the detector's frequency grid."""
    power = np.power(10.0, cells / 10.0)
    per_bin = power.sum(axis=0, dtype=np.float64)
    shares = per_bin / per_bin.sum()
    entropy = -(shares * np.log(shares)).sum() / np.log(len(shares))
    active = occupied.any(axis=1)
    # Only observed 0 -> 1 transitions count. Include clipped runs in the duration statistic.
    starts = int(np.count_nonzero(active[1:] & ~active[:-1]))
    runs = starts + int(active[0])
    intervals_ms = np.diff(times, append=2.0) * 1000
    duration = float(intervals_ms[active].sum()) / runs if runs else 0.0
    first = power[:split].mean(dtype=np.float64)
    second = power[split:].mean(dtype=np.float64)
    return {
        "mean_rssi_dbm": float(10 * np.log10(per_bin.sum() / cells.size)),
        "max_rssi_dbm": float(cells.max()),
        "noise_floor_dbm": float(np.percentile(cells, 10)),
        "occupancy_ratio": float(occupied.mean()),
        "active_bin_ratio": float(occupied.any(axis=0).mean()),
        "spectral_entropy": float(np.clip(entropy, 0, 1)),
        "burst_count": starts,
        "mean_burst_ms": duration,
        "rssi_delta_db": float(10 * np.log10(second / first)),
    }


def gap_reason(times, split, rate):
    if not 0 < split < len(times):
        return "empty_half"
    intervals = np.diff(times)
    if intervals.min() < 0.5 / rate:
        return "too_close"
    if max(times[0], 2 - times[-1], intervals.max()) > 1.5 / rate:
        return "gap"
    return None


def windows(capture, path, report, excluded):
    # These sources lack full UTC capture times. Use an explicit replay clock per file.
    origin = datetime(2000, 1, 1, tzinfo=UTC) + timedelta(days=CAPTURES.index(capture))
    name, low, high = capture.band
    report["origin"] = timestamp(origin, 0)
    report["end"] = timestamp(origin, capture.seconds)
    report["readings"] = 0
    report["excluded"] = Counter()
    blocks = iter(second_blocks(capture, path))
    current = next(blocks, None)
    previous = None
    for second in range(capture.seconds):
        block = None
        if current is not None and current[0] == second:
            _, t, matrix = current
            if matrix.shape != (len(t), capture.bins) or not np.isfinite(matrix).all():
                raise ValueError(f"Invalid power matrix at {second}s")
            report["readings"] += len(t)
            block = t, matrix
            current = next(blocks, None)
        if second:
            start = second - 1
            reason = "empty_half"
            if previous is not None and block is not None:
                split = len(previous[0])
                times = np.concatenate((previous[0], block[0] + 1))
                reason = gap_reason(times, split, capture.rate)
            if reason:
                report["excluded"][reason] += 1
                excluded.write(encode({"start_s": start, "reason": reason}) + "\n")
            else:
                cells = np.concatenate((previous[1], block[1]))
                if "threshold_dbm" not in report:
                    report["threshold_dbm"] = float(np.median(cells)) + 15
                    report["threshold_window_s"] = start
                yield {
                    "schema_version": "1.0",
                    "sample_id": f"{capture.session_id}-{start:05}",
                    "sensor_id": capture.sensor_id,
                    "timestamp": timestamp(origin, start),
                    "window_seconds": 2.0,
                    "band": {"name": name, "start_mhz": low, "end_mhz": high},
                    "features": extract(cells, times, split, report["threshold_dbm"]),
                    "collection": {
                        "session_id": capture.session_id,
                        "phase": "LIVE",
                        "ground_truth": "UNKNOWN",
                        "scenario": f"public replay / {capture.dataset} / {capture.name}",
                    },
                }
        previous = block


def build(capture, path, out, validate):
    target = out / capture.session_id
    target.mkdir(parents=True, exist_ok=True)
    quality = {"candidates": capture.seconds - 1, "accepted": 0}
    feature_path = target / "windows.jsonl"
    temp = feature_path.with_suffix(".part")
    with (
        temp.open("w", encoding="utf-8") as rows,
        (target / "excluded.jsonl").open("w", encoding="utf-8") as excluded,
    ):
        for row in windows(capture, path, quality, excluded):
            validate(row)
            rows.write(encode(row) + "\n")
            quality["accepted"] += 1
    if not quality["accepted"]:
        raise ValueError(f"No complete windows: {path}")
    temp.replace(feature_path)
    quality["windows_sha256"] = digest(feature_path)
    session = {
        "session_id": capture.session_id,
        "source": "REAL",
        "display_name": f"Public replay / {capture.dataset} / {capture.name}",
        "raw_uri": capture.url,
        "raw_sha256": capture.sha256,
        "started_at": quality["origin"],
        "ended_at": quality["end"],
        "note": "Measured spectrum. Replay UTC only. No exam labels.",
        "config": {
            **capture.info,
            "bins": capture.bins,
            "frames_per_second": capture.rate,
            "window_seconds": 2,
            "stride_seconds": 1,
            "clock": "relative_replay_utc",
            "features": "public-rf-v1",
            "power_unit": "dBm",
            "noise_percentile": 10,
            "threshold_rule": "median of first valid window + 15 dB, fixed for file",
            "threshold_dbm": quality["threshold_dbm"],
            "threshold_window_s": quality["threshold_window_s"],
            "duration": "observed runs clipped to window, no packet inference",
        },
    }
    sensor = {
        "session_id": capture.session_id,
        "sensor_id": capture.sensor_id,
        "hardware": capture.hardware,
        "location": capture.location,
    }
    manifest = {"session": session, "sensor": sensor, "quality": quality}
    (target / "manifest.json").write_text(json.dumps(manifest, indent=2) + "\n", encoding="utf-8")
    print(capture.session_id, encode(quality), flush=True)
