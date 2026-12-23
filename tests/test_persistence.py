"""Opt-in sustained occupancy scoring and legacy policy compatibility."""

from datetime import UTC, datetime, timedelta

import numpy as np
import pytest

from rfhackertone.model.candidates import PersistenceDetector
from rfhackertone.model.dataset import FEATURE_NAMES, FeatureRecord
from rfhackertone.model.delivery import live_frames
from rfhackertone.model.pipeline import EventPipeline, ScoredWindow
from rfhackertone.model.registry import ChannelModelRegistry
from rfhackertone.model.state_machine import AlertState
from rfhackertone.model.thresholds import policy_from_alert_threshold


def test_pair_confirmation_is_opt_in_and_resets_on_gap():
    policy = policy_from_alert_threshold(0.96, confirm_pair=True)
    pipeline = EventPipeline(policy)
    start = datetime(2026, 1, 1, tzinfo=UTC)

    def step(t, score):
        w = ScoredWindow(start + timedelta(seconds=t), "r", "sensor", "band", score, str(t))
        return pipeline.update([w])

    assert not step(0, 0.99).first_alert
    assert not step(1, 0.95).first_alert
    assert not step(2, 1).first_alert
    assert not step(4, 1).first_alert
    assert step(5, 0.96).first_alert
    assert not step(6, 0.98).first_alert
    assert step(7, 0.1).fused.state == AlertState.ALERT
    assert step(8, 0.1).fused.state < AlertState.ALERT
    old = policy_from_alert_threshold(0.96).build_state_machine()
    old.update(1)
    assert old.update(1).current != AlertState.ALERT


def test_duty_checks_ratio_order_and_empty_mask():
    matrix = np.zeros((3, len(FEATURE_NAMES)))
    matrix[:, FEATURE_NAMES.index("occupancy_ratio")] = [0, 0.05, 0.06]
    matrix[:, FEATURE_NAMES.index("active_bin_ratio")] = [0, 0.1, 0.05]
    assert PersistenceDetector.duty(matrix[:2]).tolist() == [0, 0.5]
    with pytest.raises(ValueError, match="occupancy_ratio"):
        PersistenceDetector.duty(matrix)


def test_persistence_training_save_load_and_live_replay(tmp_path):
    start = datetime(2026, 1, 1, tzinfo=UTC)

    def make_record(idx: int, occ: float, active: float) -> FeatureRecord:
        feats = [0.0] * len(FEATURE_NAMES)
        feats[FEATURE_NAMES.index("occupancy_ratio")] = occ
        feats[FEATURE_NAMES.index("active_bin_ratio")] = active
        return FeatureRecord(
            sample_id=f"s-{idx}",
            timestamp=start + timedelta(seconds=idx),
            sensor_id="sensor-adaptive-v2",
            band_name="2.4ghz",
            band_limits=(2400.0, 2484.0),
            window_seconds=2.0,
            features=tuple(feats),
            session_id="sess-1",
            phase="BASELINE_EMPTY",
            scenario=None,
            ground_truth="NORMAL",
        )

    data = [make_record(i, 0.05 + (i % 4) * 0.01, 0.5) for i in range(40)]
    registry = ChannelModelRegistry(candidate="persistence")
    with pytest.raises(ValueError, match="stride"):
        registry.fit(data, stride_seconds=2)
    registry.fit(data)
    registry.save(tmp_path / "pair.joblib")
    loaded = ChannelModelRegistry.load(tmp_path / "pair.joblib")
    assert loaded.policy.confirm_pair and loaded.policy.release_windows == 2
    stream = [make_record(50 + i, 0.06 + (i % 3) * 0.01, 0.5) for i in range(6)]
    offline = registry.score_batch(stream)
    live = live_frames(loaded, stream)
    for (w, _), frame in zip(offline, live, strict=True):
        assert frame.updates[0][0] == w
