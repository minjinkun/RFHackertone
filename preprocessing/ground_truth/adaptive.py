"""Recompute C features from measured PSD. Keep the reviewed v1 split immutable."""

import argparse
import json
from datetime import datetime
from pathlib import Path
from zipfile import ZipFile

import numpy as np

from ..public_rf.features import encode, gap_reason, summarize
from ..public_rf.sources import digest, raw_file
from .labels import CAPTURE
from .output import package, publish

V1 = Path(__file__).with_name("logatec-v1.zip")
V1_SHA = "03d06dbd07b25cd718b46b9c8f787639bab948a9ea6b9264292f29ee646d3ef8"
POLICY = "logatec-persistent-v2"
SENSOR = "logatec-adaptive-v2"
HISTORY = 30
WIDTH = 64
STEP = WIDTH // 2
EXCESS_DB = 5
MIN_HITS = 2


def extract_adaptive(times, cells):
    """One 2 s window and its preceding 30 s. Times are relative to window start."""
    if (
        cells.shape != (len(times), CAPTURE.bins)
        or not np.isfinite(cells).all()
        or not np.isfinite(times).all()
        or not (np.diff(times) > 0).all()
    ):
        raise ValueError("Malformed PSD history")
    lo, recent, begin, mid, end = np.searchsorted(times, [-HISTORY, -2, 0, 1, 2])
    local = times[begin:end]
    if begin - lo < 0.8 * CAPTURE.rate * HISTORY:
        raise ValueError("Insufficient measured noise history")
    if gap_reason(local, mid - begin, CAPTURE.rate):
        raise ValueError("Incomplete current window")
    floor = np.percentile(cells[lo:begin], 25, axis=0)
    # Count peaks in overlapping 12 kHz intervals. Never connect unrelated frequencies.
    hits = cells[recent:end] >= floor + EXCESS_DB
    counts = hits.reshape(len(hits), -1, STEP).sum(axis=2)
    present = counts[:, :-1] + counts[:, 1:] >= MIN_HITS
    before, after = present[begin - recent : mid - recent], present[mid - recent :]
    support = np.minimum(before.mean(axis=0), after.mean(axis=0))
    # Use recent history for ranking only. Never replace a missing frame with a hit.
    strength = support * present.mean(axis=0)
    best = int(strength.argmax())
    # Resolve occupancy to a single leading 12 kHz region of the 192 kHz slice.
    # The band power, entropy and reported floor still use all 1024 original bins.
    occupied = np.zeros((len(local), CAPTURE.bins), dtype=bool)
    if strength[best] > 0:
        left = best * STEP
        occupied[:, left : left + WIDTH] = present[begin - recent :, best, None]
    return summarize(cells[begin:end], local, mid - begin, occupied)


def measured(raw, seconds, fetch=False):
    """Stream the verified archive once. Retain only readings needed by these windows."""
    needed = np.zeros(CAPTURE.seconds, dtype=bool)
    for s in seconds:
        needed[max(s - HISTORY, 0) : s + 2] = True
    times, values = [], []
    origin = datetime.fromisoformat(CAPTURE.info["capture_date"])
    with (
        ZipFile(raw_file(CAPTURE, raw, fetch=fetch)) as archive,
        archive.open(CAPTURE.info["member"]) as stream,
    ):
        for line in stream:
            t = (datetime.fromisoformat(line.split(b'"', 4)[3].decode()) - origin).total_seconds()
            if needed[int(t)]:
                times.append(t)
                values.append(np.asarray(json.loads(line)["Measurements"], dtype=np.float32))
    return np.array(times), np.array(values)


def second(row):
    return int(row["sample_id"].rsplit("-", 1)[1])


def inputs():
    if digest(V1) != V1_SHA:
        raise ValueError("The published v1 split changed")
    with ZipFile(V1) as archive:
        data = {
            name[:-6]: [json.loads(line) for line in archive.read(name).splitlines()]
            for name in archive.namelist()
            if name.endswith(".jsonl")
        }
        return data, json.loads(archive.read("manifest.json")), archive.read("labels.csv")


def recompute(data, times, cells):
    by_second = {}
    for rows in data.values():
        for row in rows:
            s = second(row)
            if s not in by_second:
                left, right = times.searchsorted([s - HISTORY, s + 2])
                by_second[s] = extract_adaptive(times[left:right] - s, cells[left:right])
            row["features"] = by_second[s]
            row["sample_id"] = f"{POLICY}-{s:05}"
            row["sensor_id"] = SENSOR
            meta = row["collection"]
            meta["session_id"] = meta["session_id"].replace("logatec-persistent-v1-", POLICY + "-")
    return data


def save(out, data, report, labels):
    out.mkdir(parents=True, exist_ok=True)
    if (out / "logatec-v1.zip").exists():
        raise ValueError("Use a separate v2 folder")
    config = report["config"]
    for key in ("threshold_dbm", "threshold_window_s", "parent", "parent_sha256"):
        config.pop(key)
    config.update(
        proxy=POLICY,
        features="adaptive-psd-v2",
        split_sha256=V1_SHA,
        history_s=HISTORY,
        occupancy_width_bins=WIDTH,
        step_bins=STEP,
        min_hits=MIN_HITS,
        excess_db=EXCESS_DB,
        threshold_rule="Previous 30 s per-bin 25th percentile + 5 dB, inclusive",
        occupancy_rule="Leading 12 kHz group with hits in both 1 s halves",
    )
    manifest = {
        "session": {"source": "REAL", "raw_uri": CAPTURE.url, "raw_sha256": CAPTURE.sha256},
        "sensor": {"sensor_id": SENSOR, "hardware": CAPTURE.hardware, "location": CAPTURE.location},
    }
    selected = {second(r): r for split in ("dev", "test") for r in data[split]}
    report["policy"] = POLICY
    report["datasets"] = publish(
        str(out / "logatec-v2.sqlite3"), out, manifest, config, selected, POLICY, "logatec-adaptive"
    )
    for split, meta in report["blind_context"].items():
        path = out / f"{split}-context.jsonl"
        path.write_text(
            "".join(encode(r) + "\n" for r in data[f"{split}-context"]), encoding="utf-8"
        )
        meta["sha256"] = digest(path)
    (out / "labels.csv").write_bytes(labels)
    (out / "manifest.json").write_text(
        json.dumps(report, ensure_ascii=False, indent=2) + "\n", encoding="utf-8"
    )
    package(out, "logatec-v2.zip")


def build(raw, out, fetch=False):
    data, report, labels = inputs()
    seconds = {second(row) for rows in data.values() for row in rows}
    times, cells = measured(raw, seconds, fetch)
    save(out, recompute(data, times, cells), report, labels)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--raw", type=Path, required=True)
    parser.add_argument("--out", type=Path, required=True)
    parser.add_argument("--fetch", action="store_true", help="download ws.zip if missing")
    args = parser.parse_args()
    build(args.raw, args.out, args.fetch)
