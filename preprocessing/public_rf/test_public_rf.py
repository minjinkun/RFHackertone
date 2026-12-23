"""Regression checks using only the original pinned public recordings."""

import io
import json
import os
import unittest
from itertools import islice
from pathlib import Path

from .features import windows
from .publish import batches, require_binary
from .sources import CAPTURES, raw_file


@unittest.skipUnless(os.getenv("PUBLIC_RF_RAW"), "set PUBLIC_RF_RAW to the real recording cache")
class PublicRFTest(unittest.TestCase):
    def read(self, name, count):
        capture = next(c for c in CAPTURES if c.name == name)
        path = raw_file(capture, Path(os.environ["PUBLIC_RF_RAW"]), fetch=False)
        excluded = io.StringIO()
        report = {}
        records = list(islice(windows(capture, path, report, excluded), count))
        skipped = [json.loads(line) for line in excluded.getvalue().splitlines()]
        return records, report, skipped

    def test_wss24_raw_power_and_transitions(self):
        rows, stats, excluded = self.read("laboratory", 15)
        self.assertEqual((len(rows), stats["readings"], excluded), (14, 150000, []))
        self.assertEqual(len({r["sample_id"] for r in rows}), 14)
        self.assertTrue(all("ground_truth" not in r["collection"] for r in rows))
        self.assertEqual({r["window_seconds"] for r in rows}, {2})
        first = rows[0]["features"]
        self.assertEqual(len(first), 9)
        self.assertAlmostEqual(first["mean_rssi_dbm"], -55.235352, places=4)
        self.assertEqual(first["max_rssi_dbm"], -32.5)
        self.assertEqual(first["burst_count"], 548)
        self.assertAlmostEqual(first["mean_burst_ms"], 3.0641166, places=5)
        self.assertAlmostEqual(first["occupancy_ratio"], 0.25121962, places=7)
        self.assertAlmostEqual(first["rssi_delta_db"], -3.428565, places=4)

    def test_logatec_real_gaps(self):
        rows, _, skipped = self.read("20170606", 60)
        self.assertEqual([x["start_s"] for x in skipped], [26, 27, 55, 56])
        self.assertEqual({x["reason"] for x in skipped}, {"gap", "too_close"})
        self.assertTrue(rows[26]["sample_id"].endswith("-00028"))
        self.assertTrue(rows[0]["features"]["mean_burst_ms"] > 0)


@unittest.skipUnless(os.getenv("PUBLIC_RF_OUT"), "set PUBLIC_RF_OUT to the processed output")
class BatchTest(unittest.TestCase):
    def test_logatec_batch_limits_and_order(self):
        path = (
            Path(os.environ["PUBLIC_RF_OUT"]) / "public-logatec-20170606-v1" / "measurements.jsonl"
        )
        with path.open("rb") as rows, path.open("rb") as original:
            count = 0
            for data, size in batches(rows):
                self.assertLessEqual(size, 5000)
                self.assertLessEqual(len(data), 8 * 1024**2)
                self.assertEqual(data.count(b"\n"), size)
                self.assertEqual(original.read(len(data)), data)
                count += size
            self.assertEqual(original.read(), b"")
            self.assertGreater(count, 5000)


class IngestTest(unittest.TestCase):
    def test_preflight_before_b(self):
        def row(label):
            return json.dumps({"collection": {"ground_truth": label}})

        for missing in (None, "UNKNOWN", "", "HOLD", "OTHER"):
            with self.assertRaises(ValueError):
                require_binary([row("NORMAL"), row(missing)])
        require_binary([row("NORMAL"), row("ANOMALY")])
