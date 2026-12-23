"""Tune temporal alert thresholds against held-out normal sessions."""

from __future__ import annotations

from collections import defaultdict
from collections.abc import Iterable
from dataclasses import dataclass
from datetime import datetime

import numpy as np

from .state_machine import AlertState, AlertStateMachine


@dataclass(frozen=True, slots=True)
class ScoredWindow:
    timestamp: datetime
    session_id: str
    sensor_id: str
    band_name: str
    score: float

    @property
    def channel_key(self) -> tuple[str, str, str]:
        return self.session_id, self.sensor_id, self.band_name


@dataclass(frozen=True, slots=True)
class ThresholdPolicy:
    observe: float
    watch: float
    alert: float
    release: float
    release_windows: int = 8

    def build_state_machine(self) -> AlertStateMachine:
        return AlertStateMachine(
            observe_threshold=self.observe,
            watch_threshold=self.watch,
            alert_threshold=self.alert,
            release_threshold=self.release,
            release_windows=self.release_windows,
        )


@dataclass(frozen=True, slots=True)
class FalseAlertMetrics:
    alert_entries: int
    monitored_hours: float
    false_alerts_per_hour: float


@dataclass(frozen=True, slots=True)
class ThresholdSearchResult:
    policy: ThresholdPolicy
    metrics: FalseAlertMetrics
    target_false_alerts_per_hour: float
    target_met: bool


def policy_from_alert_threshold(alert: float) -> ThresholdPolicy:
    if not 0 < alert <= 1:
        raise ValueError("alert threshold must be between 0 and 1")
    watch = max(0.01, alert - 0.015)
    observe = max(0.0, alert - 0.045)
    release = max(0.0, observe - 0.05)
    return ThresholdPolicy(observe=observe, watch=watch, alert=alert, release=release)


def false_alert_metrics(
    windows: Iterable[ScoredWindow],
    policy: ThresholdPolicy,
    *,
    stride_seconds: float = 1.0,
) -> FalseAlertMetrics:
    if stride_seconds <= 0:
        raise ValueError("stride_seconds must be positive")
    records = list(windows)
    if not records:
        raise ValueError("normal validation windows are required")

    by_channel: dict[tuple[str, str, str], list[ScoredWindow]] = defaultdict(list)
    by_session: dict[str, list[datetime]] = defaultdict(list)
    for record in records:
        if not 0 <= record.score <= 1:
            raise ValueError("scores must be between 0 and 1")
        by_channel[record.channel_key].append(record)
        by_session[record.session_id].append(record.timestamp)

    alert_entries = 0
    for channel_records in by_channel.values():
        machine = policy.build_state_machine()
        for record in sorted(channel_records, key=lambda item: item.timestamp):
            transition = machine.update(record.score)
            if transition.changed and transition.current is AlertState.ALERT:
                alert_entries += 1

    monitored_seconds = 0.0
    for timestamps in by_session.values():
        monitored_seconds += max(
            stride_seconds,
            (max(timestamps) - min(timestamps)).total_seconds() + stride_seconds,
        )
    monitored_hours = monitored_seconds / 3600
    return FalseAlertMetrics(
        alert_entries=alert_entries,
        monitored_hours=monitored_hours,
        false_alerts_per_hour=alert_entries / monitored_hours,
    )


def tune_thresholds(
    normal_windows: Iterable[ScoredWindow],
    *,
    target_false_alerts_per_hour: float = 1.0,
    stride_seconds: float = 1.0,
) -> ThresholdSearchResult:
    if target_false_alerts_per_hour < 0:
        raise ValueError("target_false_alerts_per_hour must be non-negative")
    windows = list(normal_windows)
    if not windows:
        raise ValueError("normal validation windows are required")

    best: ThresholdSearchResult | None = None
    for alert in np.linspace(0.90, 0.999, 100):
        policy = policy_from_alert_threshold(float(alert))
        metrics = false_alert_metrics(windows, policy, stride_seconds=stride_seconds)
        result = ThresholdSearchResult(
            policy=policy,
            metrics=metrics,
            target_false_alerts_per_hour=target_false_alerts_per_hour,
            target_met=metrics.false_alerts_per_hour <= target_false_alerts_per_hour,
        )
        best = result
        if result.target_met:
            return result
    if best is None:  # pragma: no cover - the fixed grid is never empty
        raise RuntimeError("threshold search produced no candidates")
    return best
