from __future__ import annotations

from datetime import UTC, datetime, timedelta

import numpy as np

from rfhackertone.model.dataset import FeatureRecord
from rfhackertone.model.registry import ChannelModelRegistry


def _records(count: int = 60) -> list[FeatureRecord]:
    rng = np.random.default_rng(7)
    center = np.array([-82, -61, -93, 0.05, 0.04, 0.70, 1, 45, 1.0])
    scale = np.array([1.5, 2.0, 0.8, 0.01, 0.01, 0.03, 0.3, 8, 0.4])
    values = rng.normal(center, scale, size=(count, center.size))
    values[:, 6] = np.maximum(0, np.round(values[:, 6]))
    values[:, 7] = np.maximum(0, values[:, 7])
    start = datetime(2026, 12, 23, tzinfo=UTC)
    return [
        FeatureRecord(
            sample_id=f"sample-{index:04d}",
            timestamp=start + timedelta(seconds=index),
            sensor_id="sensor-01",
            band_name="wifi-2g",
            features=tuple(row),
            session_id="baseline-01",
            phase="BASELINE_EMPTY",
            scenario=None,
            ground_truth="NORMAL",
        )
        for index, row in enumerate(values)
    ]


def test_registry_round_trip_preserves_scores(tmp_path) -> None:
    records = _records()
    registry = ChannelModelRegistry().fit(records)
    artifact = tmp_path / "model.joblib"
    registry.save(artifact)
    loaded = ChannelModelRegistry.load(artifact)

    expected = registry.score(records[-1])
    actual = loaded.score(records[-1])

    assert loaded.channel_keys == (("sensor-01", "wifi-2g"),)
    assert actual.anomaly_score == expected.anomaly_score
    assert actual.strongest_features == expected.strongest_features
