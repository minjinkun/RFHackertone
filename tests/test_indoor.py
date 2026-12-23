import csv
import json
from pathlib import Path

import numpy as np
import pytest

from rfhackertone.model.indoor import EXTRA, SINGLE, evaluate, load, smooth
from rfhackertone.model.indoor_replay import score


def test_omissions_and_unheard():
    result = evaluate(
        np.array([True, True, False, False]), np.array([0.8, np.nan, 0.6, np.nan]), 0.5
    )
    assert result["fn"] == 0 and result["fp"] == 1
    assert result["fpr"] == 1 and result["fnr"] == 0 and result["heard"] == 2


def test_past_only_and_per_receiver():
    rows = [
        {"receiver": k, "session": "s", "second": t}
        for k, t in [("a", 1), ("b", 1), ("a", 2), ("a", 4), ("a", 5), ("a", 6)]
    ]
    actual = smooth([0, 1, 1, 0, np.nan, 1], rows, 4)
    np.testing.assert_allclose(actual, [0, 1, 0.5, 0, np.nan, 1])


def test_participant_split(tmp_path):
    path = tmp_path / "data.csv"
    with path.open("w") as f:
        w = csv.writer(f)
        w.writerow(["split", "session", "second", "receiver", "truth", *SINGLE, *EXTRA])
        w.writerow(["train", "2-1", 1, "a", "NORMAL"])
        w.writerow(["dev", "2-2", 1, "a", "NORMAL"])
    with pytest.raises(ValueError, match="participant"):
        load(path)


def test_locked_replay_profile_and_no_labels():
    profile = json.loads((Path(__file__).parents[1] / "model/indoor/one.json").read_text())
    row = {
        "profile": profile["profile"],
        "stream": 1,
        "second": 2,
        "values": dict(zip(SINGLE, [-70, 3, 1, -68, -71, 7, 2, -66], strict=True)),
    }
    assert 0 < score(profile, row) < 1
    with pytest.raises(ValueError):
        score(profile, dict(row, truth="SAME_ROOM"))
    row["values"]["max8"] = None
    with pytest.raises(ValueError):
        score(profile, row)


def test_measured_replay_matches_batch():
    import os

    from rfhackertone.model.indoor_replay import replay

    if not os.environ.get("RF_INDOOR_DIR"):
        pytest.skip("build C's indoor bundle and set RF_INDOOR_DIR")
    location = Path(__file__).parents[1] / "model/indoor"
    profile = json.loads((location / "one.json").read_text())
    results = json.loads((location / "results.json").read_text())
    _, y, s, rooms, rows = load(Path(os.environ["RF_INDOOR_DIR"]) / "shib.csv")
    streams = {r: i for i, r in enumerate(sorted(set(rooms)))}
    samples = []
    targets = []
    for split, r, label in zip(s, rows, y, strict=True):
        if split != "test" or not r["median2"]:
            continue
        values = {k: (int(r[k]) if k.startswith("count") else float(r[k])) for k in SINGLE}
        samples.append(
            {
                "profile": profile["profile"],
                "values": values,
                "stream": streams[r["receiver"]],
                "second": int(r["second"]),
            }
        )
        targets.append(label)
    output = list(replay(profile, samples))
    assert len(output) == 12364
    truth = np.array(targets)
    assert {item["decision"] for item in output} == {"NORMAL", "ANOMALY"}
    assert all(set(item) == {"stream", "second", "decision", "replay_only"} for item in output)
    pred = np.array([r["decision"] == "ANOMALY" for r in output])
    assert (pred & ~truth).sum() == results["one_balanced"]["test"]["fp"]
    assert (~pred & truth).sum() == results["one_balanced"]["test"]["fn"]
