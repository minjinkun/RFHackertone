import csv
import json
from io import BytesIO
from zipfile import ZipFile

import numpy as np

from location.benchmark import CHOSEN, benchmark, cross_validate
from location.experiment import MANUAL_ZONES, PLAN, score
from model.hackrf_spectrum.hackrf_cue_model import CHANNEL_MASKS


def test_held_out_labels_and_non_alerts_cannot_train_the_model():
    x = np.arange(32, dtype=float).reshape(16, 2)
    labels = np.array([True, False] * 8)
    groups = np.repeat(["door", "wall"], 8)
    use = np.array([True] * 7 + [False] + [True] * 6 + [False] * 2)
    contrast = np.full(16, 4.0)
    first = cross_validate(x, labels, use, groups, contrast)
    labels[(groups == "door") | ~use] ^= True
    x[~use] = -10000.0
    second = cross_validate(x, labels, use, groups, contrast)
    for name in first:
        np.testing.assert_array_equal(first[name][:7], second[name][:7])


def test_same_channel_round_keeps_missing_alerts_out_of_counts(tmp_path):
    """Synthetic round checks the pipeline only. All four transmitters use channel 6."""
    bundle = tmp_path / "round.zip"
    band = CHANNEL_MASKS[6].astype(float)
    with ZipFile(bundle, "w") as outer:
        for i, (_, target, _) in enumerate(PLAN):
            zone = list(MANUAL_ZONES)[i]
            sid = f"synthetic-{i}"
            manifest = {
                "completed": True,
                "session_id": sid,
                "target_location": target,
                "environment": {
                    "zone_id": zone,
                    "band_preset": "2.4g",
                    "scenario": "active_hotspot",
                },
                "spectrum": {"lna_db": 24, "vga_db": 24, "amp_enabled": False},
            }
            rows = []
            for window in range(18):
                active = window >= 12
                signal = band * active
                drift = (window % 4) * 0.01
                inside = target == "INSIDE"
                rows.append(
                    json.dumps(
                        {
                            "session_id": sid,
                            "zone_id": zone,
                            "window_id": window,
                            "phase": "HOTSPOT_ON" if active else "HOTSPOT_OFF",
                            "window_seconds": 10,
                            "first_mhz": 2400,
                            "bin_width_mhz": 1,
                            "min_samples_per_bin": 1216,
                            "batches": 60,
                            "mean_relative_db": (
                                -60 + drift + signal * (1.5 if inside else 6)
                            ).tolist(),
                            "peak_relative_db": (
                                -30 + drift + signal * (0.5 if inside else 3)
                            ).tolist(),
                            "std_relative_db": (5 + signal * (0.6 if inside else 1.4)).tolist(),
                            "p95_relative_db": (-50 + drift + signal * 6).tolist(),
                            "occupancy_6db": (0.1 + signal * 0.03).tolist(),
                        }
                    )
                )
            stream = BytesIO()
            with ZipFile(stream, "w") as nested:
                nested.writestr("manifest.json", json.dumps(manifest))
                nested.writestr("spectrum.jsonl", "\n".join(rows))
            outer.writestr(f"unknown-{i}.zip", stream.getvalue())
    benchmark(bundle, tmp_path)
    with (tmp_path / "held-out.csv").open(encoding="utf-8-sig") as stream:
        windows = list(csv.DictReader(stream))
    assert len(windows) == 40
    assert sum(bool(r["target"]) for r in windows) == 24
    assert {r["cue_channel"] for r in windows if r["alert"] == "1"} == {"6"}
    for row in windows:
        expected = row["target"] if row["alert"] == "1" else ""
        assert row["session_prediction"] == row["boundary_prediction"] == expected
    with (tmp_path / "comparison.csv").open(encoding="utf-8-sig") as stream:
        chosen = [r for r in csv.DictReader(stream) if r["method"] == CHOSEN]
    assert {r["split"] for r in chosen} == {"session", "boundary"}
    assert all(r["inside_correct"] == r["outside_correct"] == "10" for r in chosen)
    assert [r["no_alert"] for r in score(bundle)] == [1, 1, 1, 1]
