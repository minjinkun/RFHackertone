"""Reproduce the planning study offline with two public ZIP files. No model fitting."""

import csv
import hashlib
import io
import sys
from collections import defaultdict
from itertools import pairwise
from pathlib import Path
from statistics import median, quantiles
from zipfile import ZipFile

UCI = "ee6f1fd4b1b7f357a38ceaa366b7bbb8463806af2b81ab15a5792a21b82de6f0"
ROOM = "89869311a3661a5f5df412c43fecd92cbe6b1a12b04447a17d2ffe57d3d7989c"


def rows(path, digest, member):
    with path.open("rb") as f:
        if hashlib.file_digest(f, "sha256").hexdigest() != digest:
            raise ValueError(f"Unexpected ZIP contents: {path}")
    with ZipFile(path) as z, z.open(member) as raw:
        yield from csv.DictReader(io.TextIOWrapper(raw, encoding="utf-8"))


def check_uci(path):
    data = list(rows(path, UCI, "raw_rssi.csv"))
    same = sum(r["rssiOne"] == r["rssiTwo"] for r in data)
    unique = len({tuple(r.values()) for r in data})
    print(f"UCI: {len(data)} rows, {unique} distinct rows, {same} equal RSSI pairs")
    for label in ("INSIDE", "IN_VESTIBULE", "OUTSIDE"):
        v = [int(r["rssiOne"]) for r in data if r["locationStatus"] == label]
        q = quantiles(v, n=10, method="inclusive")
        print(label, len(v), "p10/median/p90", q[0], median(v), q[8])


def sample(data, start):
    segment = [(t - start, k, r) for t, k, r in data if start <= t < start + 120_000]
    if segment != sorted(segment, key=lambda x: x[0]):
        raise ValueError("Clock reversal in study segment")
    windows = [any(s <= t < s + 2_000 for t, _, _ in segment) for s in range(0, 119_000, 1_000)]
    print(start, "ms:", len(segment), "observations,", sum(windows), "/", len(windows), "nonempty")
    return segment


def first_minute(segment):
    # Only the strength check of the proposed baseline audit, not a full acceptance test.
    strongest = []
    for start in range(0, 60_000, 10_000):
        values = defaultdict(list)
        for t, key, rssi in segment:
            if start <= t < start + 10_000:
                values[key].append(rssi)
        strongest.append(max(median(v) for v in values.values()))
    center = median(strongest)
    scale = max(3, 1.4826 * median(abs(v - center) for v in strongest))
    suspect = [i + 1 for i, v in enumerate(strongest) if abs(v - center) > 3 * scale]
    return strongest, center, suspect


def check_room(path):
    # Take consecutive observations only. Never sort across a reset of the source clock.
    for user in range(1, 5):
        data = [
            (int(r["ts"]), r["mac"], int(r["rssi"])) for r in rows(path, ROOM, f"user{user}.csv")
        ]
        resets = sum(a[0] > b[0] for a, b in pairwise(data))
        print(f"user{user}: {len(data)} readings, {resets} time reversals")
        if user == 1:
            sample(data, 0)
            print("dense reference", first_minute(sample(data, 80_275_655)))
        segment = []
        start = previous = data[0][0]
        for t, key, rssi in data:
            if t < previous or t >= start + 60_000:
                if len({dt // 1000 for dt, _, _ in segment}) == 60:
                    values, center, suspect = first_minute(segment)
                    if any(values[i - 1] > center for i in suspect):
                        print(start, values, center, suspect)
                        break
                start, segment = t, []
            segment.append((t - start, key, rssi))
            previous = t


if __name__ == "__main__":
    folder = Path(sys.argv[1])
    check_uci(folder / "uci.zip")
    check_room(folder / "room.zip")
