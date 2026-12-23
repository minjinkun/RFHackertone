from __future__ import annotations

import json
from dataclasses import replace
from datetime import UTC, datetime, timedelta
from pathlib import Path

import pytest
from jsonschema import Draft202012Validator, FormatChecker

from rfhackertone.model.events import DashboardEvents
from rfhackertone.model.pipeline import ScoredWindow, frames
from rfhackertone.model.state_machine import AlertState
from rfhackertone.model.thresholds import (
    false_alert_metrics,
    policy_from_alert_threshold,
    tune_thresholds,
)

POLICY = policy_from_alert_threshold(0.995)
START = datetime(2026, 1, 1, tzinfo=UTC)
SCHEMA = Path(__file__).resolve().parents[1] / "contracts/dashboard.stream-message.schema.json"
VALIDATOR = Draft202012Validator(json.loads(SCHEMA.read_text()), format_checker=FormatChecker())


def windows(scores, sensors=("a",), session="room", offset=0):
    return [
        ScoredWindow(START + timedelta(seconds=offset + i), session, s, "2g", score)
        for i, score in enumerate(scores)
        for s in sensors
    ]


def messages(rows):
    adapter = DashboardEvents("test")
    return [m for frame in frames(rows, POLICY) for m in adapter.apply(frame)]


def test_one_alert_per_fused_event_and_ids():
    rows = windows([0.99] * 12 + [0.1] * 10, ("a", "b"))
    metrics = false_alert_metrics(rows, POLICY)
    assert metrics.alert_entries == 1
    assert metrics.monitored_hours == pytest.approx(22 / 3600)
    stream = messages(rows)
    assert stream == messages(rows[::-1])
    assert len({m["message_id"] for m in stream}) == len(stream)
    for item in stream:
        VALIDATOR.validate(item)
    events = [m for m in stream if m["type"] != "score_update"]
    assert events[0]["payload"]["state"] == "ALERT"
    assert len({m["payload"]["event_id"] for m in events}) == 1
    assert [e["type"] for e in events].count("event_closed") == 1
    assert events[-1]["payload"]["status"] == "RESOLVED"
    assert events[-1]["payload"]["duration_seconds"] == 12


def test_sustained_alarm_reports_time_in_alert_even_with_one_entry():
    rows = windows([1] * 100, ("a", "b"))
    metrics = false_alert_metrics(rows, POLICY)
    assert metrics.alert_entries == 1
    assert metrics.alert_time_fraction == pytest.approx(93 / 100)


def test_gap_does_not_extend_exposure_or_sustain_alarm():
    rows = windows([1] * 6) + windows([1] * 6, offset=3606)
    metrics = false_alert_metrics(rows, POLICY)
    assert metrics.alert_entries == 0
    assert metrics.monitored_hours == pytest.approx(12 / 3600)
    assert not any(m["type"] == "event_upsert" for m in messages(rows))


def test_duplicate_time_rejected_and_sessions_isolated():
    rows = windows([1] * 6)
    with pytest.raises(ValueError, match="duplicate"):
        list(frames(rows + rows, POLICY))
    assert all(
        f.fused.state < AlertState.WATCH
        for f in frames(rows + windows([1] * 6, session="next", offset=6), POLICY)
    )


def test_strict_policy_and_sensor_dropout():
    strict = replace(POLICY, require_multiple=True)
    rows = windows([1] * 20) + windows([1] * 8, ("b",))
    result = list(frames(rows, strict))
    assert result[7].first_alert
    assert result[-1].fused.state == AlertState.WATCH
    assert result[-1].updates[0][1].current == AlertState.WATCH
    assert false_alert_metrics(windows([1] * 20), strict).alert_entries == 0


def test_tuning_counts_corroborated_watch_alerts():
    rows = windows([0.95] * 10, ("a", "b"))
    search = tune_thresholds(rows, target_false_alerts_per_hour=0)
    assert search.target_met
    assert search.policy.watch > 0.95
    assert not tune_thresholds(windows([1] * 12), target_false_alerts_per_hour=0).target_met


def test_gap_closes_tracking_and_restarts_under_new_identity():
    rows = windows([1] * 12) + windows([1] * 12, offset=100)
    events = [m for m in messages(rows) if m["type"] != "score_update"]
    assert len({e["payload"]["event_id"] for e in events}) == 2
    closed = next(m for m in events if m["type"] == "event_closed")
    assert closed["payload"]["duration_seconds"] == 4
    assert closed["payload"]["ended_at"] < closed["payload"]["updated_at"] == closed["emitted_at"]
    assert false_alert_metrics(rows, POLICY).alert_entries == 2
