"""Offline checks for the policy, bundled real observations and evaluation boundary."""

import csv
import hashlib
import json
import os
import unittest
from collections import Counter, defaultdict
from pathlib import Path
from zipfile import ZipFile

from .__main__ import POLICY, role
from .labels import CAPTURE, US, Box, classify


class PolicyTest(unittest.TestCase):
    # Rectangle boundary tests only. No RF values are generated.
    def test_consensus_requires_same_cutoff_time_and_frequency(self):
        clip = (0, 30 * US)
        a = Box(4 * US, 9 * US, 0, 99, 2)
        b = Box(6 * US, 11 * US, 50, 99, 3)
        self.assertEqual(classify(clip, {3: ([a], [b])}, 5), ("ANOMALY", "shared_span", "3/2/3"))
        self.assertEqual(classify(clip, {3: ([a], [b])}, 4)[0], "UNKNOWN")
        self.assertEqual(classify(clip, {3: ([a], []), 6: ([], [b])}, 6)[0], "UNKNOWN")
        for other in (Box(6 * US, 11 * US, 51, 99, 3), Box(6 * US + 1, 11 * US, 50, 99, 3)):
            self.assertEqual(classify(clip, {3: ([a], [other])}, 6)[0], "UNKNOWN")

    def test_short_marks_edges_and_unreviewed_time(self):
        clip = (1, 30 * US)
        boxes = [Box(1, US, 0, 3, 2), Box(10 * US, 12 * US, 0, 3, 3)]
        settings = {0: (boxes, boxes)}
        self.assertEqual(classify(clip, settings, 0)[1], "outside_review")
        self.assertEqual(classify(clip, settings, 1)[0], "UNKNOWN")
        self.assertEqual(classify(clip, settings, 10)[0], "NORMAL")
        self.assertEqual(classify(clip, settings, 29)[0], "UNKNOWN")
        hour = 3600 * US
        self.assertEqual(role((20 * hour - 1, 20 * hour + 1), "NORMAL", False), "crosses_split")


class BundleTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        with ZipFile(Path(__file__).with_name("logatec-v1.zip")) as archive:
            cls.files = {key: archive.read(key) for key in archive.namelist()}
        cls.meta = json.loads(cls.files["manifest.json"])
        cls.labels = list(csv.DictReader(cls.files["labels.csv"].decode().splitlines()))
        cls.rows = {
            name.removesuffix(".jsonl"): [json.loads(l) for l in data.splitlines()]
            for name, data in cls.files.items()
            if name.endswith(".jsonl")
        }

    def test_export_integrity_and_balance(self):
        self.assertEqual(self.meta["raw_sha256"], CAPTURE.sha256)
        self.assertEqual(
            hashlib.sha256(self.files["labels.csv"]).hexdigest(), self.meta["labels_csv_sha256"]
        )
        self.assertEqual(
            Counter(r["ground_truth"] for r in self.labels),
            {"NORMAL": 1059, "ANOMALY": 129, "UNKNOWN": 1638},
        )
        for name, normal, anomaly in (("dev", 791, 85), ("test", 208, 43)):
            dataset = self.meta["datasets"][name]
            self.assertEqual(dataset["summary"]["by_source"], {"REAL": normal + anomaly})
            self.assertEqual(
                hashlib.sha256(self.files[name + ".jsonl"]).hexdigest(), dataset["sha256"]
            )
            self.assertEqual(
                Counter(r["collection"]["ground_truth"] for r in self.rows[name]),
                {"NORMAL": normal, "ANOMALY": anomaly},
            )

    def test_no_shared_review_or_rf_between_roles(self):
        all_rows = self.rows["dev"] + self.rows["test"]
        audit = {int(r["start_s"]): r for r in self.labels}
        clips = defaultdict(set)
        baseline = 0
        prior = -2
        previous = None
        for r in all_rows:
            s = int(r["sample_id"].rsplit("-", 1)[1])
            item, info = audit[s], r["collection"]
            self.assertGreater(s, prior)
            self.assertEqual(item["ground_truth"], info["ground_truth"])
            self.assertEqual(info["session_id"], POLICY + "-" + item["role"])
            self.assertEqual(len(r["features"]), 9)
            self.assertEqual(r["window_seconds"], 2)
            if info["ground_truth"] == "ANOMALY":
                self.assertTrue(item["references"])
                self.assertEqual(info["phase"], "INJECTED_ANOMALY")
            group = item["role"]
            if group == "baseline":
                self.assertEqual(info["ground_truth"], "NORMAL")
                group = "fit" if baseline < 96 else "calibration"
                baseline += 1
            clips[item["review_start_us"]].add(group)
            if previous != (group, info["ground_truth"]):
                self.assertGreaterEqual(s - prior, 2)
            previous, prior = (group, info["ground_truth"]), s
        self.assertEqual(baseline, 128)
        self.assertTrue(all(len(groups) == 1 for groups in clips.values()))

    def test_blind_replay_contains_all_and_only_real_features_for_scoring(self):
        for split, name in (("validation", "dev"), ("test", "test")):
            key = split + "-context"
            meta = self.meta["blind_context"][split]
            self.assertEqual(hashlib.sha256(self.files[key + ".jsonl"]).hexdigest(), meta["sha256"])
            replay = {r["sample_id"]: r for r in self.rows[key]}
            self.assertTrue(
                all(
                    r["collection"]["ground_truth"] == "UNKNOWN"
                    and r["collection"]["phase"] == "LIVE"
                    for r in replay.values()
                )
            )
            score = [
                r for r in self.rows[name] if r["collection"]["session_id"] == f"{POLICY}-{split}"
            ]
            self.assertEqual(len(score), meta["scored_labels"])
            for r in score:
                for field in ("timestamp", "sensor_id", "band", "features"):
                    self.assertEqual(r[field], replay[r["sample_id"]][field])
        self.assertLess(
            self.rows["validation-context"][-1]["timestamp"],
            self.rows["test-context"][0]["timestamp"],
        )

    @unittest.skipUnless(os.getenv("PUBLIC_RF_OUT"), "set PUBLIC_RF_OUT to C's replay folder")
    def test_exact_parent_values(self):
        origin = Path(os.environ["PUBLIC_RF_OUT"]) / CAPTURE.session_id / "windows.jsonl"
        targets = defaultdict(list)
        for rows in self.rows.values():
            for row in rows:
                targets[row["sample_id"][-5:]].append(row)
        with origin.open(encoding="utf-8") as src:
            for line in src:
                parent = json.loads(line)
                for row in targets.pop(parent["sample_id"][-5:], []):
                    for field in ("window_seconds", "timestamp", "sensor_id", "band", "features"):
                        self.assertEqual(parent[field], row[field])
        self.assertFalse(targets)
