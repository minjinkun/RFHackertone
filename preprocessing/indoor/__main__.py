"""Build a local indoor evidence bundle. Never modify B's v1 training database."""

import argparse
import csv
import json
import sqlite3
from collections import Counter
from pathlib import Path

from .acquire import digest, verify
from .references import albacete, bbil, campus, jaen, known_infrastructure, uex
from .victoria import victoria
from .windows import FIELDS, OTHER, shib


def save_windows(folder):
    db = sqlite3.connect(folder / "indoor.sqlite3")
    counts = Counter()
    try:
        with db, (folder / "shib.csv").open() as data:
            db.execute(
                "CREATE TABLE windows (split TEXT, session TEXT, second INTEGER, "
                "receiver TEXT, truth TEXT, proxy_label TEXT, "
                + ", ".join(k + " REAL" for k in FIELDS + OTHER)
                + ", PRIMARY KEY(session,second,receiver))"
            )
            for row in csv.DictReader(data):
                proxy = {
                    "SAME_ROOM": "ANOMALY",
                    "OTHER_ROOM": "NORMAL",
                    "UNKNOWN": "UNKNOWN",
                }[row["truth"]]
                counts[(row["split"], proxy)] += 1
                values = [
                    row[k] for k in ("split", "session", "second", "receiver", "truth")
                ] + [proxy]
                values.extend(float(row[k]) if row[k] else None for k in FIELDS + OTHER)
                db.execute(
                    "INSERT INTO windows VALUES ("
                    + ",".join("?" for _ in values)
                    + ")",
                    values,
                )
            db.execute(
                "CREATE VIEW observed AS SELECT * FROM windows WHERE "
                "proxy_label!='UNKNOWN' AND median2 IS NOT NULL"
            )
    finally:
        db.close()
    return {f"{key[0]}/{key[1]}": v for key, v in sorted(counts.items())}


def build(root, out, download):
    size = verify(root, download)
    out.mkdir(exist_ok=True, parents=True)
    if any(out.iterdir()):
        raise ValueError("Use a new output directory to preserve previous builds")
    report = {
        "source_files": size,
        "shib": shib(root, out / "shib.csv"),
        "window_labels": save_windows(out),
    }
    for fn in (jaen, albacete, bbil, uex, campus, known_infrastructure, victoria):
        print("Building", fn.__name__, flush=True)
        report[fn.__name__] = fn(root, out)
    (out / "report.json").write_text(
        json.dumps(report, indent=2, sort_keys=True) + "\n"
    )
    files = sorted(out.iterdir())
    (out / "SHA256SUMS").write_text("".join(f"{digest(p)}  {p.name}\n" for p in files))


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("root", type=Path)
    parser.add_argument("output", type=Path)
    parser.add_argument("--download", action="store_true")
    args = parser.parse_args()
    build(args.root, args.output, args.download)
