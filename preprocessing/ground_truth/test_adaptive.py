"""Paired checks on measured v1 and v2 observations."""

import json
import os
import unittest
from itertools import pairwise
from pathlib import Path
from zipfile import ZipFile

import numpy as np

from .adaptive import (
    HISTORY,
    POLICY,
    SENSOR,
    V1,
    extract_adaptive,
    inputs,
    measured,
    second,
)


class AdaptiveTest(unittest.TestCase):
    def test_same_split_and_unmodified_power(self):
        data, report, labels = inputs()
        roles = {}
        with ZipFile(V1.with_name("logatec-v2.zip")) as archive:
            self.assertEqual(archive.read("labels.csv"), labels)
            meta = json.loads(archive.read("manifest.json"))
            self.assertEqual(meta["raw_sha256"], report["raw_sha256"])
            self.assertEqual(meta["roles"], report["roles"])
            self.assertNotIn("threshold_dbm", meta["config"])
            observed = {}
            for name, previous in data.items():
                new = [json.loads(line) for line in archive.read(name + ".jsonl").splitlines()]
                for old, row in zip(previous, new, strict=True):
                    s = second(old)
                    before, after = old["collection"], row["collection"]
                    self.assertEqual(row["sample_id"], f"{POLICY}-{s:05}")
                    self.assertEqual(row["sensor_id"], SENSOR)
                    for key in ("timestamp", "band", "window_seconds"):
                        self.assertEqual(old[key], row[key])
                    for key in ("scenario", "phase", "ground_truth"):
                        self.assertEqual(before[key], after[key])
                    self.assertEqual(
                        before["session_id"].replace("-v1-", "-v2-"), after["session_id"]
                    )
                    if name in ("dev", "test"):
                        roles[s] = after["session_id"]
                    else:
                        self.assertIn(after["ground_truth"], ("NORMAL", "ANOMALY"))
                    features = row["features"]
                    self.assertEqual(features, observed.setdefault(s, features))
                    self.assertLessEqual(features["occupancy_ratio"], features["active_bin_ratio"])
                    self.assertIn(features["active_bin_ratio"], (0, 1 / 16))
                    for key in (
                        "mean_rssi_dbm",
                        "max_rssi_dbm",
                        "noise_floor_dbm",
                        "spectral_entropy",
                        "rssi_delta_db",
                    ):
                        self.assertAlmostEqual(features[key], old["features"][key], places=8)
        for a, b in pairwise(sorted(roles)):
            if roles[a] != roles[b]:
                self.assertGreaterEqual(b - a, HISTORY + 2)

    @unittest.skipUnless(os.getenv("PUBLIC_RF_RAW"), "set PUBLIC_RF_RAW for raw replay checks")
    def test_no_future_or_missing_values(self):
        with ZipFile(V1.with_name("logatec-v2.zip")) as archive:
            rows = [json.loads(line) for line in archive.read("dev.jsonl").splitlines()]
        s = second(rows[0])
        t, x = measured(Path(os.environ["PUBLIC_RF_RAW"]), [s, s + 1])
        t -= s
        actual = extract_adaptive(t, x)
        self.assertEqual(actual, extract_adaptive(t[t < 2], x[t < 2]))
        for key, expected in rows[0]["features"].items():
            self.assertAlmostEqual(expected, actual[key], places=8)
        for mask in (t >= 0, t < 1, (t < 0) | (t >= 2)):
            with self.assertRaises(ValueError):
                extract_adaptive(t[mask], x[mask])
        with self.assertRaises(ValueError):
            extract_adaptive(np.flip(t), x)
