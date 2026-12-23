import hashlib
import json
from datetime import timedelta
from pathlib import Path

import pytest

from rfhackertone.model import logatec
from rfhackertone.model.dataset import load_jsonl
from rfhackertone.model.registry import ChannelModelRegistry


def test_unverified_export_cannot_enter_experiment(tmp_path):
    source = tmp_path / "unknown.jsonl"
    source.write_text("{}\n")
    with pytest.raises(ValueError, match="public-logatec"):
        logatec.split_export(source, tmp_path / "run")
    assert not (tmp_path / "run").exists()


def test_replay_boundaries_and_frozen_artifact(tmp_path, monkeypatch):
    fixture = Path(__file__).resolve().parents[1] / "contracts/examples/model.feature-windows.jsonl"
    row = json.loads(fixture.read_text().splitlines()[0])
    row["collection"].update(
        session_id="public-logatec-20170606-v1", phase="LIVE", ground_truth="UNKNOWN"
    )
    row["sensor_id"] = "logatec"
    row["band"] = {"name": "srd-868", "start_mhz": 863, "end_mhz": 870}
    source = tmp_path / "sample.jsonl"
    # Simulate long gaps and windows crossing each boundary.
    with source.open("w") as stream:
        for hour, count in [(0, 20), (12, 12), (16, 12), (20, 12)]:
            for offset in range(-2 if hour else 0, count):
                when = logatec.ORIGIN + timedelta(hours=hour, seconds=offset)
                row["timestamp"] = when.isoformat()
                row["sample_id"] = str(when)
                print(json.dumps(row), file=stream)
    monkeypatch.setattr(logatec, "EXPORT_SHA256", hashlib.sha256(source.read_bytes()).hexdigest())
    monkeypatch.setattr(logatec, "METHODS", ("zscore",))
    output = tmp_path / "run"
    report = logatec.run(source, output)
    assert report["windows"] == {
        "train": 21,
        "calibration": 13,
        "validation": 13,
        "test": 12,
        "purged": 3,
    }
    train = load_jsonl(output / "train.jsonl")
    assert all((r.phase, r.ground_truth) == ("LIVE", "UNKNOWN") for r in train)
    with pytest.raises(ValueError, match="no normal baseline"):
        ChannelModelRegistry().fit(train)
    artifact = ChannelModelRegistry.load(output / "zscore.joblib")
    counts = artifact.training_summary[train[0].channel_key]
    assert (counts.training_windows, counts.calibration_windows) == (21, 13)
    assert artifact.selection_end == logatec.ORIGIN + timedelta(hours=20)
    assert report["false_positive_rate"] is None
    assert report["methods"]["zscore"]["test"]["alert_entries"] == 0
