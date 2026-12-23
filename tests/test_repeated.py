"""Repeated short RF excursions share the normal A → B event pipeline."""

import json
from dataclasses import replace
from datetime import UTC, datetime, timedelta
from pathlib import Path

import pytest
from jsonschema import Draft202012Validator, FormatChecker

from rfhackertone.model.dataset import load_jsonl
from rfhackertone.model.delivery import live_frames
from rfhackertone.model.events import DashboardEvents
from rfhackertone.model.pipeline import ScoredWindow, frames
from rfhackertone.model.registry import ChannelModelRegistry
from rfhackertone.model.state_machine import AlertState, PowerChange
from rfhackertone.model.thresholds import policy_from_alert_threshold

POLICY = policy_from_alert_threshold(0.965)
ROOT = Path(__file__).resolve().parents[1]


def pattern(starts, *, peak=-95, high=0.99, width=1):
    for t in range(max(starts) + width + 1):
        now = datetime(2026, 1, 1, tzinfo=UTC) + timedelta(seconds=t)
        delta = 6 if t in starts else -6 if t - width in starts else 0
        yield ScoredWindow(
            now,
            "exam",
            "sensor",
            "band",
            high if delta else 0.1,
            power_change=PowerChange(now, delta, peak),
        )


def test_independent_peaks_trigger_one_alert_and_a_dashboard_reason():
    rows = list(pattern([0, 3, 9, 14, 18]))
    decisions = list(frames(rows, POLICY))
    assert [i for i, f in enumerate(decisions) if f.first_alert] == [10]
    adapter = DashboardEvents("demo")
    events = [m for f in decisions for m in adapter.apply(f) if m["type"] != "score_update"]
    events.extend(adapter.finish("exam"))
    schema = ROOT / "contracts/dashboard.stream-message.schema.json"
    validator = Draft202012Validator(json.loads(schema.read_text()), format_checker=FormatChecker())
    for message in events:
        validator.validate(message)
        assert message["payload"]["reason_codes"] == ["REPEATED_SIGNAL"]
    assert events[-1]["type"] == "event_closed"
    assert len({m["payload"]["event_id"] for m in events}) == 1
    assert not any(f.first_alert for f in frames(rows, replace(POLICY, require_multiple=True)))


def test_repetition_requires_separate_short_high_scoring_pulses():
    for rows in (
        pattern([0]),
        pattern([0, 5]),
        pattern([0, 2, 4]),
        pattern([0, 10, 21]),
        pattern([0, 4, 9], high=0.94),
        pattern([0, 5, 10], width=3),
        (replace(w, power_change=None) for w in pattern([0, 4, 8])),
    ):
        assert not any(f.first_alert for f in frames(rows, POLICY))
    assert any(f.first_alert for f in frames(pattern([0, 6, 12], width=2), POLICY))


def test_gaps_and_channel_or_level_changes_do_not_combine_peaks():
    rows = list(pattern([0, 4, 8]))
    other = list(pattern([0, 4, 8], peak=-80))
    for trial in (
        rows[:6] + rows[7:],
        rows[:6] + other[6:],
        rows[:6] + [replace(w, sensor_id="second") for w in rows[6:]],
        rows[:6] + [replace(w, session_id="next") for w in rows[6:]],
        rows[:6] + [replace(w, band_name="other") for w in rows[6:]],
    ):
        assert not any(f.first_alert for f in frames(trial, POLICY))


def test_demo_stream_and_file_agree_without_changing_old_model():
    pytest.importorskip("torch")
    folder = ROOT / "model/logatec"
    old = ChannelModelRegistry.load(folder / "lstm.joblib")
    new = ChannelModelRegistry.load(folder / "lstm-repeated.joblib")
    assert new.detect_repeats and not old.detect_repeats
    assert old.policy == new.policy
    records = load_jsonl(folder / "periodic_95.jsonl")
    original = list(live_frames(old, records))
    live = list(live_frames(new, records))
    assert live == list(frames((w for w, _ in new.score_batch(records)), new.policy))
    assert [f.fused.max_score for f in original] == [f.fused.max_score for f in live]
    assert not any(f.first_alert for f in original)
    assert [i + 2 for i, f in enumerate(live) if f.first_alert] == [30]
    assert not any(
        f.fused.state == AlertState.ALERT
        for f in live_frames(new, load_jsonl(folder / "control.jsonl"))
    )


def test_smaller_power_steps_need_four_confirmations():
    def weaker(starts):
        for row in pattern(starts):
            change = row.power_change
            yield replace(row, power_change=replace(change, delta_db=change.delta_db * 0.4))

    assert not any(f.first_alert for f in frames(weaker([0, 4, 8]), POLICY))
    assert [i for i, f in enumerate(frames(weaker([0, 4, 8, 12]), POLICY)) if f.first_alert] == [13]
    assert not any(f.first_alert for f in frames(weaker([0, 7, 14, 21]), POLICY))
