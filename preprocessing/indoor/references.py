"""Build labelled measurements without assigning conduct or using received power as truth."""

import csv
import io
from collections import Counter, defaultdict
from zipfile import ZipFile

import numpy as np

from .windows import FIELDS, features


def csv_rows(archive, member):
    with archive.open(member) as raw:
        yield from csv.DictReader(io.TextIOWrapper(raw))


def jaen(root, out):
    # Map the order of FIRST occurrences in the locked p1.csv to the publisher's IDs.
    # Digitised from plane.pdf. Entrances, passageways and ambiguous points stay unknown.
    with (root / "p1.csv").open() as src:
        ids = dict.fromkeys(r["mac"] for r in csv.DictReader(src))
    lookup = dict(zip(ids, (1, 6, 3, 2, 8, 5, 4, 7), strict=True))
    points = {
        1: (16, 17),
        2: (23, 24),
        3: (26, 27, 28),
        4: (5, 6, 7, 8, 9),
        5: (21, 22),
        6: (18, 19),
        7: (3, 4),
        8: (13, 14),
    }
    counters = Counter()
    sample_counts = Counter()
    with (out / "jaen.csv").open("w", newline="") as dst:
        writer = csv.writer(dst, lineterminator="\n")
        writer.writerow(["point", "beacon", "second", "truth", *FIELDS])
        for point in range(1, 29):
            same = next((k for k, group in points.items() if point in group), None)
            buckets = defaultdict(lambda: defaultdict(list))
            with (root / f"p{point}.csv").open() as src:
                for row in csv.DictReader(src):
                    key = lookup[row["mac"]]
                    buckets[key][int(row["time"]) // 1000].append(float(row["dato"]))
                    sample_counts[key] += 1
            seconds = [t for b in buckets.values() for t in b]
            start = min(seconds)
            for beacon, stream in sorted(buckets.items()):
                label = (
                    "UNKNOWN"
                    if same is None
                    else ("SAME_ROOM" if beacon == same else "OTHER_ROOM")
                )
                for t in range(start + 1, max(seconds) + 1):
                    x = features(stream, t)
                    if x[0] is not None:
                        writer.writerow([point, beacon, t - start, label, *x])
                        counters[label] += 1
    if [sample_counts[i] for i in range(1, 9)] != [
        4019,
        2896,
        4136,
        4267,
        4090,
        4177,
        4176,
        4217,
    ]:
        raise ValueError("published beacon totals do not match")
    return {"observations": sample_counts.total(), "observed_windows": dict(counters)}


def uex(root, out):
    # UEx gives deployment/beacon/slot aliases, not raw advertising payloads.
    summary = {}
    with ZipFile(root / "clas.zip") as z:
        for deployment in range(1, 4):
            prefix = f"UEx multi-slotindooroutdoor DB/data/Deployment_{deployment}/set{deployment}_"

            def values(field, dtype, prefix=prefix):
                with z.open(prefix + field + ".csv") as stream:
                    return np.loadtxt(stream, delimiter=",", dtype=dtype)

            rssi = values("rss", "i2")
            code = values("code", "i2")
            valid = (rssi >= -127) & (rssi < 0)
            if (
                not ((rssi == -200) | valid).all()
                or not (code[:, 0] == deployment).all()
            ):
                raise ValueError("unexpected UEx rows")
            beacon, slot = code[:, 3], code[:, 4]
            if not (
                ((1 <= beacon) & (beacon <= 30)) & ((1 <= slot) & (slot <= 6))
            ).all():
                raise ValueError("unexpected UEx aliases")
            # Policy exercise. Reserve physical beacon 30 in each deployment as a negative control.
            enrolled = beacon != 30
            keys = {(b, s) for b in range(1, 30) for s in range(1, 7)}
            index = np.zeros((31, 7), dtype=bool)
            for pair in keys:
                index[pair] = True
            matched = index[beacon, slot]
            summary[deployment] = {
                "rows": len(rssi),
                "no_reading": int((~valid).sum()),
                "registered": int((valid & enrolled).sum()),
                "dropped": int((valid & matched).sum()),
                "control": int((valid & ~enrolled).sum()),
                "wrong_drop": int((valid & matched & ~enrolled).sum()),
                "miss_if_slot1_only": int((valid & enrolled & (slot != 1)).sum()),
            }
            np.savez_compressed(
                out / f"uex-{deployment}.npz",
                raw_row=np.flatnonzero(valid) + 1,
                rssi=rssi[valid],
                code=code[valid],
                timestamp=values("tms", "i8")[valid],
                zone=values("zoneId", "i2")[valid],
                registered=enrolled[valid],
                radio_map=values("idxRadioMap", "i1")[valid],
                evaluation=values("idxEvaluation", "i1")[valid],
            )
    return summary


def albacete(root, out):
    # Validate the numeric sector mapping in the combined data against the two floor files.
    with (root / "beacon_metadata.csv").open() as src:
        floors = [r["floor"] for r in csv.DictReader(src, delimiter=";")]
    counts = Counter()
    with (out / "albacete.csv").open("w", newline="") as dst:
        writer = csv.writer(dst, lineterminator="\n")
        writer.writerow(["power", "sector", "sample", "beacon", "rssi", "floor_label"])
        for power, stem in ((0, "Tx0"), (-4, "Tx_4"), (-8, "Tx_8")):

            def load(side, stem=stem):
                return np.loadtxt(
                    root / (stem + side + ".csv"), delimiter=",", skiprows=1, dtype=int
                )

            a, b = load("A"), load("B")
            if not np.array_equal(load("")[:, :6], np.vstack([a, b])[:, :6]):
                raise ValueError("unexpected combined floor data")
            for code, room, rows in (("A", "first_floor", a), ("B", "ground_floor", b)):
                for i, row in enumerate(rows, 1):
                    for j, source_floor in enumerate(floors):
                        label = "SAME_FLOOR" if room == source_floor else "OTHER_FLOOR"
                        writer.writerow(
                            [power, str(row[-1]) + code, i, j + 1, row[j], label]
                        )
                        counts[label] += 1
    return counts


def campus(root, out):
    """AP coordinates are source truth. Only the documented high-obstacle wall gets a side label."""
    summary = {}
    for folder in sorted((root / "campus").glob("*Obs*")):
        site = folder.name.split("_")[0]
        ap = np.loadtxt(folder / "aploc.csv", delimiter=",")
        data = np.loadtxt(folder / "nodeloc_ss.csv", skiprows=1, delimiter=",")
        if data.shape[1] != len(ap) + 6:
            raise ValueError("AP count mismatch")
        x, y = data[:, 4:6].T
        # HighObs has a concrete divider at x=8.4. Points ON the divider are not used.
        side = np.full((len(x), len(ap)), -1, dtype="i1")
        if site == "highObs":
            mask = (x != 8.4) & (y < 6.3)
            side[mask] = (x[mask, None] < 8.4) != (ap[None, :, 0] < 8.4)
        np.savez_compressed(
            out / f"campus-{site}.npz",
            rx=data[:, 4:6],
            tx=ap,
            rssi=data[:, 6:].astype("i2"),
            across_divider=side,
        )
        summary[site] = {
            "scans": len(x),
            "ap": len(ap),
            "other_side": int((side == 1).sum()),
            "same_side": int((side == 0).sum()),
        }
    return summary


def bbil(root, out):
    summary = {}
    with ZipFile(root / "bbil.zip") as z:
        for experiment in ("experiment1", "experiment2"):
            edges = (
                [1, 2, 3, 8, 9, 10, 11, 12, 13]
                if experiment == "experiment1"
                else list(range(50, 59))
            )
            data = []
            split = []
            trials = []
            files = sorted(
                n
                for n in z.namelist()
                if n.startswith(experiment + "/") and n.endswith("_data_wide.csv")
            )
            for index, name in enumerate(files):
                for row in csv_rows(z, name):
                    data.append(
                        [float(row["realx"]), float(row["realy"])]
                        + [float(row.get(f"edge_{e}", "nan")) for e in edges]
                    )
                    split.append(name.split("/")[1])
                    trials.append(index)
            values = np.array(data)
            np.savez_compressed(
                out / f"bbil-{experiment}.npz",
                xy=values[:, :2],
                rssi=values[:, 2:],
                split=split,
                trial=trials,
                receiver=edges,
            )
            summary[experiment] = {
                "trials": len(files),
                "interpolated_positions": dict(Counter(split)),
            }
    return summary


def known_infrastructure(root, out):
    """Deployment-specific negatives. Never use the receiver room as the transmitter label."""
    counts = Counter()

    def export(site, rows):
        # Pseudonyms are local to this one source file. Do not export a device lookup.
        keys = {}

        def measurements():
            for line, source, rssi in rows:
                if -127 <= int(rssi) < 0:
                    yield line, keys.setdefault(source, len(keys) + 1), int(rssi)

        records = np.fromiter(
            measurements(),
            dtype=[("raw_row", "i4"), ("local_source", "i2"), ("rssi", "i2")],
        )
        np.savez_compressed(
            out / f"fixed-{site}.npz", rows=records, role="FIXED_INFRASTRUCTURE"
        )
        counts[site] = len(records)

    with ZipFile(root / "room.zip") as z:
        for i in range(1, 5):
            export(
                f"house{i}",
                (
                    (n, r["mac"], r["rssi"])
                    for n, r in enumerate(csv_rows(z, f"user{i}.csv"), 1)
                ),
            )
    with ZipFile(root / "uci435.zip") as z:
        for path in z.namelist():
            if path.endswith(".csv"):
                site = "library-unlocated" if "Unlabeled" in path else "library-located"
                export(
                    site,
                    (
                        (n, k, v)
                        for n, r in enumerate(csv_rows(z, path), 1)
                        for k, v in r.items()
                        if k.startswith("b")
                    ),
                )
    with ZipFile(root / "uci.zip") as z:
        unique = {}
        for n, r in enumerate(csv_rows(z, "raw_rssi.csv"), 1):
            # These two columns are identical throughout the release.
            if r["rssiOne"] != r["rssiTwo"]:
                raise ValueError("unexpected receiver data")
            unique.setdefault(tuple(r.values()), (n, r["name"], r["rssiOne"]))
        export("entrance", unique.values())
    return counts
