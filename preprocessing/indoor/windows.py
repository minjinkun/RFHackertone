"""Causal per-source BLE features. Reject contradictory room records before computing history."""

import csv
from collections import defaultdict
from datetime import datetime
from math import floor
from statistics import median, quantiles

ROOMS = ("living", "bedroom", "kitchen", "stairs")
FIELDS = ("median2", "count2", "iqr2", "max2", "median8", "count8", "iqr8", "max8")
OTHER = ("other2", "margin2", "other8", "margin8")


def stats(values):
    if not values:
        return [None] * 4
    q = (
        quantiles(values, n=4, method="inclusive")
        if len(values) > 1
        else [values[0]] * 3
    )
    return [median(values), len(values), q[2] - q[0], max(values)]


def features(buckets, second):
    """Only one stream per session/source. Each bucket is one completed second."""
    short = buckets.get(second - 1, []) + buckets.get(second, [])
    if not short:
        return [None] * len(FIELDS)
    # Do not carry a prior transmission across two consecutive empty seconds.
    long = []
    empty = 0
    for t in range(second, second - 8, -1):
        values = buckets.get(t, [])
        empty = 0 if values else empty + 1
        if empty == 2:
            break
        long.extend(values)
    return stats(short) + stats(long)


def add_other_receivers(vectors, room):
    own = vectors[room]
    result = list(own)
    for column in (0, 4):
        others = [
            v[column]
            for name, v in vectors.items()
            if name != room and v[column] is not None
        ]
        best = max(others, default=None)
        delta = (
            own[column] - best if own[column] is not None and best is not None else None
        )
        result.extend([best, delta])
    return result


def shib(root, output):
    gateways = {name: defaultdict(list) for name in ROOMS}
    counts = {}
    with output.open("w", newline="") as handle:
        writer = csv.writer(handle, lineterminator="\n")
        writer.writerow(
            ["split", "session", "second", "receiver", "truth", *FIELDS, *OTHER]
        )
        for path in sorted((root / "shibdata/data").glob("*/*.csv")):
            name = path.stem
            split = (
                "test"
                if name == "freeliving"
                else ("train" if int(name.split("-")[0]) <= 7 else "dev")
            )
            for buckets in gateways.values():
                buckets.clear()
            labels = defaultdict(set)
            seen = {}
            rows = 0
            with path.open() as src:
                for row in csv.DictReader(src):
                    t = datetime.fromisoformat(row["timestamp"])
                    second = floor((t - datetime(2017, 1, 1)).total_seconds())
                    key = (row["gateway"], row["seqno"], t)
                    rows += 1
                    value = float(row["rssi"])
                    room = row["true_room"].replace("livingroom", "living")
                    if room not in ROOMS or not -127 <= value < 0:
                        raise ValueError("unexpected SHiB data")
                    labels[second].add(room)
                    if key in seen:
                        if seen[key] != value:
                            raise ValueError("conflicting receiver measurements")
                        continue
                    seen[key] = value
                    gateways[row["gateway"]][second].append(value)
            counts[name] = {"rows": rows, "packets": len(seen)}
            min_time = min(labels)
            for second, rooms in labels.items():
                if len(rooms) != 1:
                    for stream in gateways.values():
                        stream.pop(second, None)
            for t in sorted(labels):
                if t - 1 not in labels or len(labels[t] | labels[t - 1]) != 1:
                    continue
                vectors = {r: features(gateways[r], t) for r in ROOMS}
                for r in ROOMS:
                    if vectors[r][0] is None:
                        continue
                    label = "ANOMALY" if r in labels[t] else "NORMAL"
                    writer.writerow(
                        [
                            split,
                            name,
                            t - min_time,
                            r,
                            label,
                            *add_other_receivers(vectors, r),
                        ]
                    )
    return counts
