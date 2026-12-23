import csv
import io
import json
import os
import sqlite3
from contextlib import closing
from pathlib import Path
from zipfile import ZipFile

import numpy as np
import pytest

from .__main__ import save
from .field import context, label, records
from .radio import SPS


def test_bundled_measurements_have_only_two_classes():
    with ZipFile(Path(__file__).with_name("radio.zip")) as archive:
        for file, count in (("wifi", 300), ("lte", 168)):
            rows = list(csv.DictReader(io.StringIO(archive.read(file + ".csv").decode())))
            assert len(rows) == count
            groups = {}
            for r in rows:
                assert groups.setdefault(r["group"], r["split"]) == r["split"]
            for split in ("train", "dev", "test"):
                assert {r["label"] for r in rows if r["split"] == split} == {
                    "NORMAL",
                    "ANOMALY",
                }


def test_database_disallows_other_labels(tmp_path):
    with closing(sqlite3.connect(":memory:")) as db, pytest.raises(sqlite3.IntegrityError):
        save(db, tmp_path, "wifi", ("f",), [("dev", 1, 1, "UNKNOWN", 1)])


def test_ground_truth_must_cover_entire_observation():
    r = {
        "start_ms": 0,
        "end_ms": 4000,
        "verified": True,
        "activity": "chatgpt",
        "confirmed_lte_nr_data": False,
    }
    assert label("chatgpt", [r], 0, 2000) == "ANOMALY"
    assert label("phone_use", [r], 0, 2000) == "ANOMALY"
    assert label("search", [r], 0, 2000) == "NORMAL"
    assert label("cellular", [r], 0, 2000) == "NORMAL"
    assert label("forbidden_tx", [r], 0, 2000) is None
    assert label("chatgpt", [r], 3000, 5000) is None
    assert label("chatgpt", [r, dict(r, verified=False)], 0, 2000) is None
    assert label("chatgpt", [dict(r, activity="UNKNOWN")], 0, 2000) is None
    assert label("cellular", [dict(r, confirmed_lte_nr_data=0)], 0, 2000) is None
    assert label("search", [], 0, 2000) is None


def test_own_phone_alignment_no_imputation():
    a = {"ms": 0, "host_tx": 12, "host_rx": 15}
    b = {
        "ms": 1990,
        "host_tx": 7,
        "host_rx": 21,
        "wifi_dbm": -60,
        "lte_rsrp": -80,
        "lte_age_ms": 1998,
    }
    assert context([a, b, dict(b, ms=2001, wifi_dbm=-20)], 0, 2000) == {
        "wifi_dbm": -60,
        "host_rx_delta": 6,
    }
    assert context([a, b], 1000, 3000) == {}


@pytest.mark.skipif(not os.getenv("RF_ACTIVITY_RAW"), reason="supply the measured IQ cache")
def test_signed_iq_layout_matches_original_tdms(tmp_path):
    from nptdms import TdmsFile

    root = Path(os.environ["RF_ACTIVITY_RAW"])
    data = TdmsFile.read(root / "lte/0.tdms")["IQ Signal"]
    # Only a format test on the real NIST samples. No field data or activity claim.
    path = tmp_path / "iq"
    np.stack([data[k][: 2 * SPS] for k in ("I Data", "Q Data")], axis=1).astype("<i2").tofile(path)
    trial = {
        "equipment": "ADALM-PLUTO",
        "sample_rate": SPS,
        "center_hz": 1770000000,
        "session": "format",
        "start_ms": 0,
        "continuous": True,
        "consent": True,
        "intervals": [
            {
                "start_ms": 0,
                "end_ms": 2000,
                "verified": True,
                "session": "format",
                "confirmed_lte_nr_data": True,
            }
        ],
    }
    assert not list(records(path, trial, "forbidden_tx"))
    with pytest.raises(ValueError, match="mixed session"):
        list(records(path, dict(trial, phone=[{"session": "other", "ms": 1}]), "cellular"))
    (row,) = list(records(path, trial, "cellular"))
    with ZipFile(Path(__file__).with_name("radio.zip")) as archive:
        expected = next(csv.DictReader(io.StringIO(archive.read("lte.csv").decode())))
    assert row["proctor"] == {} and row["label"] == "ANOMALY"
    assert row["sdr"] == pytest.approx({k: float(expected[k]) for k in row["sdr"]})
    assert "session" not in json.dumps(row)
