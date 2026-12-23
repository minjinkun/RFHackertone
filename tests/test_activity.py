import csv
import json
import os
from pathlib import Path

import pytest

from rfhackertone.model.activity import FEATURES, decision, fit, read

ROOT = Path(__file__).parents[1] / "model/activity"


@pytest.mark.parametrize("task", FEATURES)
def test_no_missing_measurements_or_label_leakage(task):
    profile = json.loads((ROOT / f"{task}.json").read_text())
    values = dict.fromkeys(FEATURES[task], 0.0)
    for bad in ({}, dict(values, label="NORMAL"), dict.fromkeys(values, float("nan"))):
        with pytest.raises(ValueError):
            decision(profile, bad)
    assert decision(dict(profile, bias=0), values) == "ANOMALY"
    assert decision(dict(profile, bias=-1), values) == "NORMAL"


def test_group_guards(tmp_path):
    p = tmp_path / "test.csv"
    header = "split,group,sample,label,f\n"
    p.write_text(header + "train,a,1,NORMAL,1\ndev,a,2,NORMAL,2\n")
    with pytest.raises(ValueError, match="leakage"):
        read(p, ("f",))
    p.write_text(header + "train,a,1,UNKNOWN,1\n")
    with pytest.raises(ValueError, match="binary"):
        read(p, ("f",))


@pytest.mark.parametrize("task", FEATURES)
@pytest.mark.skipif(not os.getenv("RF_ACTIVITY_DIR"), reason="unpack C radio.zip")
def test_measured_binary_parity(task):
    path = Path(os.environ["RF_ACTIVITY_DIR"]) / f"{task}.csv"
    profile, result = fit(path, task)
    assert profile == json.loads((ROOT / f"{task}.json").read_text())
    assert result == json.loads((ROOT / "results.json").read_text())[task]
    with path.open() as f:
        rows = [r for r in csv.DictReader(f) if r["split"] == "test"]
    predictions = [decision(profile, {k: float(r[k]) for k in FEATURES[task]}) for r in rows]
    assert set(predictions) == {"ANOMALY", "NORMAL"}
    assert (
        sum(a != b["label"] for a, b in zip(predictions, rows, strict=True))
        == result["test"]["fp"] + result["test"]["fn"]
    )
