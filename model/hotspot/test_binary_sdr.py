"""Regression checks on the seven measured-v1 captures, not a blind benchmark."""

import csv
import json
from pathlib import Path
from tempfile import TemporaryDirectory
from unittest import TestCase

from model.hotspot.binary_sdr import THRESHOLD, classify, decision
from model.hotspot.replay_binary import DATA, cut, replay
from preprocessing.hackrf import spectra


class BinarySDRTest(TestCase):
    @classmethod
    def setUpClass(cls):
        cls.calibrated, cls.report = replay()
        cls.rows = list(spectra(DATA / "corner-01.zip"))

    def test_calibration_and_recording_splits(self):
        self.assertEqual(round(self.calibrated, 6), THRESHOLD)
        self.assertEqual(len(self.report), 14)
        self.assertEqual(sum(r["used_for_cut"] for r in self.report), 7)
        self.assertEqual(sum(r["truth"] == "ANOMALY" for r in self.report), 6)
        self.assertEqual(sum(r["windows"] for r in self.report), 98)
        self.assertEqual(sum(r["alert_windows"] for r in self.report), 15)
        for r in self.report:
            others = [x for x in self.report if x["capture"] != r["capture"]]
            self.assertEqual(len(others), 12)
            self.assertEqual(r["other_six_cut"], round(cut(others), 6))
            self.assertEqual(r["other_six_decision"], r["truth"])
            self.assertEqual(r["decision"], r["truth"])
            if r["capture"] == "hall-01" and r["phase"] == "ON":
                self.assertEqual(r["truth"], "NORMAL")
                self.assertEqual(r["mean_other_six_decision"], "ANOMALY")
                self.assertEqual(r["alerts_in_18_omissions"], 4)
            if r["capture"] == "corner-01" and r["phase"] == "ON":
                self.assertFalse(r["used_for_cut"])
                self.assertEqual(r["first_alert_s"], 60)
                self.assertEqual(r["alerts_in_18_omissions"], 4)

    def test_stream_matches_report_without_experiment_fields_or_future(self):
        fields = {"phase", "window_id", "zone_id", "wifi_scan_count"}
        with (DATA / "index.csv").open(encoding="utf-8") as index:
            for entry in csv.DictReader(index):
                path = DATA / entry["file"]
                clean = [
                    {**{k: v for k, v in row.items() if k not in fields}, "session_id": "x"}
                    for row in spectra(path)
                ]
                results = list(classify(clean))
                self.assertEqual(list(classify(clean[:33])), results[:11])
                self.assertEqual(
                    [r["end_index"] for r in results], [*range(20, 30), *range(32, 36)]
                )
                for row in self.report:
                    if row["capture"] != path.stem:
                        continue
                    interval = results[:10] if row["phase"] == "OFF" else results[10:]
                    self.assertAlmostEqual(max(r["score"] for r in interval), row["peak"])
                    self.assertEqual(
                        sum(r["decision"] == "ANOMALY" for r in interval), row["alert_windows"]
                    )
        with TemporaryDirectory() as tmp:
            raw = Path(tmp) / "spectrum.jsonl"
            raw.write_text("\n".join(map(json.dumps, self.rows)), encoding="utf-8")
            self.assertEqual(list(classify(spectra(raw))), list(classify(self.rows)))

    def test_invalid_sweeps_do_not_turn_into_normal_decisions(self):
        self.assertEqual(decision(THRESHOLD, THRESHOLD), "ANOMALY")
        with self.assertRaises(ValueError):
            list(classify(self.rows, float("nan")))
        for changes in (
            {"bin_width_mhz": 2},
            {"batches": 0},
            {"mean_relative_db": self.rows[0]["mean_relative_db"][:-1]},
            {"peak_relative_db": [None] * 84},
            {"session_id": "other"},
            {"timestamp": self.rows[0]["timestamp"]},
        ):
            with self.subTest(changes=tuple(changes)), self.assertRaises(ValueError):
                list(classify([self.rows[0], {**self.rows[1], **changes}, *self.rows[2:]]))
        with self.assertRaisesRegex(ValueError, "interrupted baseline"):
            list(classify([self.rows[0], *self.rows[2:]]))
        with self.assertRaisesRegex(ValueError, "180 s"):
            list(classify(self.rows[:17]))
