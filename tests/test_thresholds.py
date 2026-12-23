from __future__ import annotations

from datetime import UTC, datetime, timedelta

from rfhackertone.model.thresholds import (
    ScoredWindow,
    false_alert_metrics,
    policy_from_alert_threshold,
    tune_thresholds,
)


def _windows(scores: list[float]) -> list[ScoredWindow]:
    start = datetime(2026, 12, 23, tzinfo=UTC)
    return [
        ScoredWindow(
            timestamp=start + timedelta(seconds=index),
            session_id="validation-01",
            sensor_id="sensor-01",
            band_name="wifi-2g",
            score=score,
        )
        for index, score in enumerate(scores)
    ]


def test_false_alert_metric_counts_alert_entries() -> None:
    metrics = false_alert_metrics(_windows([1.0] * 12), policy_from_alert_threshold(0.99))

    assert metrics.alert_entries == 1
    assert metrics.false_alerts_per_hour == 300.0


def test_threshold_search_picks_lowest_policy_meeting_target() -> None:
    result = tune_thresholds(_windows([0.2] * 120), target_false_alerts_per_hour=1.0)

    assert result.target_met
    assert result.policy.alert == 0.9
    assert result.metrics.false_alerts_per_hour == 0.0
