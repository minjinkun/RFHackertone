"""Replay A's fixed alert rule on C's existing ten-second AP measurements."""

import csv
import itertools
import json
from datetime import datetime, timedelta
from pathlib import Path
from zipfile import ZipFile

DATA = Path(__file__).resolve().parent / "measured-v1"
REFERENCE = 18
FLOOR_DBM = -75
WINDOW = timedelta(seconds=10)


def alerts(windows):
    """Emit the first alert per session-local AP, without labels or radio names."""
    known = set()
    previous = set()
    alerted = set()
    last = None
    for index, (start, levels) in enumerate(windows):
        if index < REFERENCE:
            known.update(levels)
        else:
            if start - last != WINDOW:
                previous.clear()
            candidates = {key for key, dbm in levels.items() if dbm >= FLOOR_DBM} - known
            for key in sorted((candidates & previous) - alerted):
                alerted.add(key)
                yield index, key
            previous = candidates
        last = start


def evaluate(path):
    """Use the published v1 sessions only. Read the recorded means without imputation."""
    with ZipFile(path) as z:
        meta = json.loads(z.read("manifest.json"))
        rows = [json.loads(line) for line in z.read("features.jsonl").splitlines()]
    if not meta["completed"] or meta["windows"] != 36:
        raise ValueError("expected a complete v1 session")
    levels = [{} for _ in range(36)]
    starts = [None] * 36
    labels = {}
    for row in rows:
        i = row["window_id"]
        key = row["device_key"]
        start = datetime.fromisoformat(row["timestamp"])
        if row["session_id"] != meta["session_id"] or row["window_seconds"] != 10:
            raise ValueError("unexpected session or duration")
        if starts[i] not in (None, start) or key in levels[i]:
            raise ValueError("inconsistent window")
        starts[i] = start
        if row["measurement_status"] == "VALID" and row["mean_rssi_dbm"] is not None:
            levels[i][key] = row["mean_rssi_dbm"]
            labels[i, key] = row["ground_truth"]
    if None in starts or any(b - a < WINDOW for a, b in itertools.pairwise(starts)):
        raise ValueError("missing or overlapping window")
    events = list(alerts(zip(starts, levels, strict=True)))
    # Target keys, experiment timing and location are used only after decisions.
    target = set(meta["target_device_keys"])
    onset = datetime.fromisoformat(meta["hotspot_on_at"])
    delays = [
        (starts[i] + WINDOW - onset).total_seconds()
        for i, k in events
        if k in target and starts[i] >= onset
    ]
    return {
        "zone": meta["environment"]["zone_id"],
        "location": meta["target_location"],
        "target_delay_s": min(delays, default=None),
        "normal_alerts": sum(labels[e] == "NORMAL" for e in events),
        "unknown_alerts": sum(labels[e] == "UNKNOWN" for e in events),
        "candidate_aps": len(events),
    }


def main():
    with (DATA / "index.csv").open(encoding="utf-8") as f:
        for entry in csv.DictReader(f):
            print(json.dumps(evaluate(DATA / entry["file"])))


if __name__ == "__main__":
    main()
