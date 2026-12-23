import hashlib
import json
import os
from pathlib import Path

import pytest

from rfhackertone.model import logatec


def test_unverified_export_cannot_enter_experiment(tmp_path):
    source = tmp_path / "source.jsonl"
    source.write_text("{}\n")
    with pytest.raises(ValueError, match="reviewed"):
        logatec.reviewed(source)


def test_unreviewed_rows_fail_even_if_digest_was_approved(tmp_path, monkeypatch):
    root = Path(__file__).resolve().parents[1]
    row = json.loads(
        (root / "contracts/examples/model.feature-windows.jsonl").read_text().splitlines()[0]
    )
    row["collection"].update(phase="LIVE", ground_truth="UNKNOWN")
    source = tmp_path / "source.jsonl"
    source.write_text(json.dumps(row) + "\n")
    monkeypatch.setitem(
        logatec.REPLAY_HASHES,
        hashlib.sha256(source.read_bytes()).hexdigest(),
        row["collection"]["session_id"],
    )
    with pytest.raises(ValueError, match="binary"):
        logatec.reviewed(source)


@pytest.mark.skipif(not os.getenv("RF_ADAPTIVE_DIR"), reason="unpack C logatec-v2.zip")
def test_reviewed_replay_no_third_outcome(tmp_path):
    model = Path(__file__).parents[1] / "model/logatec-v2/selected.joblib"
    for split, n in (("validation", 490), ("test", 251)):
        source = Path(os.environ["RF_ADAPTIVE_DIR"]) / f"{split}-context.jsonl"
        target = tmp_path / "result"
        cut = logatec.calibrate(model, source.with_name("validation-context.jsonl"))
        with pytest.raises(ValueError, match="development"):
            logatec.calibrate(model, source.with_name("test-context.jsonl"))
        logatec.replay(model, source, target, cut)
        rows = [json.loads(r) for r in target.read_text().splitlines()]
        assert len(rows) == n and len({r["sample_id"] for r in rows}) == n
        assert {r["decision"] for r in rows} == {"NORMAL", "ANOMALY"}
        assert all("ground_truth" not in r and "state" not in r for r in rows)
