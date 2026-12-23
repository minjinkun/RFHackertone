from __future__ import annotations

import json
from pathlib import Path

import pytest

from rfhackertone.model.dataset import FeatureValidationError, load_jsonl

ROOT = Path(__file__).resolve().parents[1]


def test_load_contract_example() -> None:
    records = load_jsonl(ROOT / "contracts/examples/model.feature-windows.jsonl")

    assert len(records) == 2
    assert records[0].channel_key == ("sensor-01", "wifi-2g")
    assert len(records[0].features) == 9


def test_rejects_non_finite_feature(tmp_path: Path) -> None:
    source = ROOT / "contracts/examples/model.feature-windows.jsonl"
    record = json.loads(source.read_text(encoding="utf-8").splitlines()[0])
    record["features"]["mean_rssi_dbm"] = float("nan")
    target = tmp_path / "invalid.jsonl"
    target.write_text(json.dumps(record), encoding="utf-8")

    with pytest.raises(FeatureValidationError, match="must be finite"):
        load_jsonl(target)
