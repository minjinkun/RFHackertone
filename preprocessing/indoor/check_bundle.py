"""Verify the released indoor bundle. The prediction step never receives test coordinates."""

import argparse
import json
import sqlite3
from collections import Counter
from pathlib import Path

import numpy as np

from .acquire import digest
from .victoria import ZONES, zone_truth


def verify(folder):
    for line in (folder / "SHA256SUMS").read_text().splitlines():
        checksum, name = line.split("  ")
        if digest(folder / name) != checksum:
            raise ValueError(f"file changed: {name}")
    conn = sqlite3.connect(
        (folder / "indoor.sqlite3").resolve().as_uri() + "?mode=ro", uri=True
    )
    try:
        assert conn.execute("pragma integrity_check").fetchone() == ("ok",)
        assert set(conn.execute("SELECT DISTINCT proxy_label FROM windows")) == {
            ("NORMAL",),
            ("ANOMALY",),
        }
        assert conn.execute(
            "SELECT COUNT(*) FROM windows WHERE median2 IS NULL"
        ).fetchone() == (0,)
        assert conn.execute(
            "SELECT COUNT(*) FROM observed WHERE split='test'"
        ).fetchone() == (12364,)
        assert not conn.execute(
            "SELECT session FROM windows GROUP BY session HAVING COUNT(DISTINCT split)>1"
        ).fetchall()
    finally:
        conn.close()
    audit = Counter()
    for site in ZONES:
        with np.load(folder / f"uvic-{site}.npz", allow_pickle=False) as data:
            assert not set(map(tuple, data["train_xy"])) & set(
                map(tuple, data["test_xy"])
            )
            labels = zone_truth(data["bounds"], data["test_xy"])
            center = zone_truth(data["bounds"], data["estimate"])
            assert np.array_equal(labels, data["truth"])
            for k, guess, action in zip(labels, center, data["action"], strict=True):
                audit[f"{k}/center/{guess}"] += 1
                audit[f"{k}/filter/{action}"] += 1
    for i in (1, 2, 3):
        with np.load(folder / f"uex-{i}.npz", allow_pickle=False) as data:
            assert (data["rssi"] != -200).all()
            assert np.array_equal(data["code"][:, 3] != 30, data["registered"])
    return dict(sorted(audit.items()))


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("bundle", type=Path)
    args = parser.parse_args()
    print(json.dumps(verify(args.bundle), indent=2))
