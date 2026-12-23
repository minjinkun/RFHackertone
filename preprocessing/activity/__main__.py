"""Reproduce two separate binary radio benchmarks and anonymous exam background counts."""

import argparse
import csv
import json
import re
import sqlite3
from contextlib import closing
from pathlib import Path
from zipfile import ZIP_DEFLATED, ZipFile, ZipInfo

import numpy as np
from nptdms import TdmsFile
from scipy.io import loadmat

from ..indoor.acquire import open_source, verify
from .radio import IQ_NAMES, SPEC_NAMES, SPS, spectrogram, spectrum


def pluto(path):
    m = loadmat(path)
    x, y = m["X"], m["Y"]
    if x.shape != (224, 224, 1, 1500) or not np.array_equal(
        y, np.repeat(np.eye(3), 500, axis=0)
    ):
        raise ValueError("PLUTO source labels changed")
    for index in range(300):
        frame = index % 100
        split = "train" if frame < 60 else ("dev" if frame < 80 else "test")
        offset = index * 5
        label = "NORMAL" if y[offset, 1] else "ANOMALY"
        yield split, index, index, label, *spectrogram(x[:, :, 0, offset : offset + 5])


def nist(root):
    with (root / "1.4MHz_test_config_1.4MHz.csv").open() as f:
        config = list(csv.DictReader(f))
    if len(config) != 42:
        raise ValueError("expected 42 physical configurations")
    for k, row in enumerate(config):
        group = k % 21
        if (
            any(row[f] != config[group][f] for f in ("total_rb", "start_rb"))
            or int(row["config"]) != k
        ):
            raise ValueError("paired resource allocations changed")
        # Both modulations for a given start and width stay together.
        split = (
            "dev"
            if group in (1, 4, 6, 13)
            else ("test" if group in (0, 3, 16, 17) else "train")
        )
        label = "ANOMALY" if int(row["total_rb"]) >= 3 else "NORMAL"
        data = TdmsFile.read(root / f"lte/{k}.tdms")
        h = data["Header Data"]
        if (
            h["IQ_samples_per_second"][0] != SPS
            or h["carrier_frequency"][0] != 1770000000
        ):
            raise ValueError("unexpected radio settings")
        channel = data["IQ Signal"]
        i, q = channel["I Data"][:], channel["Q Data"][:]
        if i.shape != q.shape or len(i) != 5 * SPS:
            raise ValueError("incomplete recording")
        for start in range(4):
            sl = slice(start * SPS, (start + 2) * SPS)
            yield (
                split,
                group,
                4 * k + start,
                label,
                *spectrum(i[sl].astype("f4") + np.complex64(1j) * q[sl]),
            )


def exams(path):
    result = {}
    # Ignore packet addresses and clock fields entirely. No subject or conduct labels.
    pattern = rb"\bch=\s*(\d+).*?\bs=\s*(-?\d+)\s+n=\s*(-?\d+)\s+snr=\s*(-?\d+)"
    with ZipFile(path) as archive:
        for name in sorted(archive.namelist()):
            if not name.endswith(".txt"):
                continue
            rows = np.array(re.findall(pattern, archive.read(name)), dtype=int)
            name = "empty" if "baseline" in name else "exam_" + str(1 + len(result))
            result[name] = {
                "packets": len(rows),
                "channels": len(np.unique(rows[:, 0])),
                "rssi_dbm_p10_p50_p90": np.percentile(
                    rows[:, 1], [10, 50, 90]
                ).tolist(),
            }
    if len(result) != 6 or "empty" not in result:
        raise ValueError("unexpected classroom files")
    return result


def save(db, out, task, names, rows):
    path = out / f"{task}.csv"
    db.execute(f"""CREATE TABLE {task}(
        split TEXT NOT NULL CHECK(split IN ('train','dev','test')), grp INTEGER NOT NULL,
        sample INTEGER PRIMARY KEY, label TEXT NOT NULL CHECK(label IN ('NORMAL','ANOMALY')),
        {", ".join(f"{k} REAL NOT NULL" for k in names)})""")
    with path.open("w", newline="") as dest:
        writer = csv.writer(dest, lineterminator="\n")
        writer.writerow(["split", "group", "sample", "label", *names])
        for split, group, sample, label, *x in rows:
            if len(x) != len(names) or not np.isfinite(x).all():
                raise ValueError("invalid features")
            record = [split, group, sample, label, *map(float, x)]
            db.execute(
                f"INSERT INTO {task} VALUES ({','.join('?' * len(record))})", record
            )
            writer.writerow(record)
    if db.execute(
        f"SELECT grp FROM {task} GROUP BY grp HAVING count(DISTINCT split)>1"
    ).fetchone():
        raise ValueError("split leakage")


def build(root, out, fetch=False):
    manifest = json.loads(Path(__file__).with_name("sources.json").read_text())
    if fetch and not (root / "pluto.mat").exists():
        # Mendeley provides a temporary download URL. Only the stable file ID is pinned.
        item = manifest["pluto.mat"]
        with open_source(item["url"]) as response:
            item["url"] = json.load(response)["url"]
    verify(root, fetch, manifest=manifest)
    out.mkdir(exist_ok=False, parents=True)
    with closing(sqlite3.connect(out / "activity.sqlite3")) as db, db:
        save(db, out, "wifi", SPEC_NAMES, pluto(root / "pluto.mat"))
        save(db, out, "lte", IQ_NAMES, nist(root))
    report = exams(root / "exam.zip")
    (out / "classroom.json").write_text(json.dumps(report, indent=2) + "\n")
    with ZipFile(out / "radio.zip", "w") as archive:
        for path in (
            out / "wifi.csv",
            out / "lte.csv",
            Path(__file__).with_name("NOTICE.txt"),
        ):
            archive.writestr(
                ZipInfo(path.name), path.read_bytes(), compress_type=ZIP_DEFLATED
            )


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("root", type=Path)
    parser.add_argument("out", type=Path)
    parser.add_argument("--fetch", action="store_true")
    args = parser.parse_args()
    build(args.root, args.out, args.fetch)
