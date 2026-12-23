"""Binary replay of reviewed LOG-a-TEC v1/v2 samples. Training uses the normal selector."""

import argparse
import hashlib
import json
from datetime import UTC, datetime
from pathlib import Path

import numpy as np

from .dataset import read_jsonl
from .registry import ChannelModelRegistry
from .thresholds import binary_threshold

ORIGIN = datetime(2000, 1, 9, tzinfo=UTC)
REPLAY_HASHES = {
    "6c9b828386e6979e308d1773b1001819faa36c0bb9e12dc0f3175ad296ec5142": "logatec-persistent-v1-validation",
    "4faa17e8eedf0214b42979086a578fcefb836ec9b81f4ff1994fcfae38df4321": "logatec-persistent-v1-test",
    "cb5f1c2bded7883931277c88c61e56feef3866f8b85a62e50f8ad4f6ba9e835d": "logatec-persistent-v2-validation",
    "b3389bc1b42476dcf2f43e36e192e1d135690bfd88b28fe055b2646cf2b5716c": "logatec-persistent-v2-test",
}


def reviewed(path):
    data = path.read_bytes()
    expected = REPLAY_HASHES.get(hashlib.sha256(data).hexdigest())
    if not expected:
        raise ValueError("expected reviewed C validation or test replay")
    rows = list(read_jsonl(data.decode().splitlines(), str(path), ordered=True))
    for row in rows:
        if (
            row.session_id != expected
            or row.window_seconds != 2
            or (row.ground_truth, row.phase)
            not in (("NORMAL", "VALIDATION_NORMAL"), ("ANOMALY", "INJECTED_ANOMALY"))
        ):
            raise ValueError("inconsistent binary labels")
    return rows


def calibrate(model, validation):
    rows = reviewed(validation)
    if not rows[0].session_id.endswith("-validation"):
        raise ValueError("calibration requires the development split")
    registry = ChannelModelRegistry.load(model)
    scores = registry.score_batch(rows)
    if [w.sample_id for w, _ in scores] != [r.sample_id for r in rows]:
        raise ValueError("score order changed")
    y = np.array([r.ground_truth == "ANOMALY" for r in rows])
    return binary_threshold(y, np.array([w.score for w, _ in scores]))


def replay(model, source, output, cut):
    if not 0 <= cut <= 1:
        raise ValueError("invalid decision threshold")
    rows = reviewed(source)
    registry = ChannelModelRegistry.load(model)
    scores = registry.score_batch(rows)
    with output.open("w", encoding="utf-8") as dest:
        for window, _ in scores:
            item = {
                "sample_id": window.sample_id,
                "sensor_id": window.sensor_id,
                "band_name": window.band_name,
                "session_id": window.session_id,
                "timestamp": window.timestamp.isoformat(),
                "model_version": registry.model_version,
                "anomaly_score": window.score,
                "decision": "ANOMALY" if window.score >= cut else "NORMAL",
            }
            print(json.dumps(item, allow_nan=False), file=dest)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    for name in ("model", "source", "output"):
        parser.add_argument(name, type=Path)
    parser.add_argument("--validation", type=Path, required=True)
    args = parser.parse_args()
    replay(args.model, args.source, args.output, calibrate(args.model, args.validation))
