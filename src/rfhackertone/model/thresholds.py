"""Tune temporal alert thresholds against held-out normal sessions."""

from __future__ import annotations

import math
from collections import defaultdict
from collections.abc import Iterable
from dataclasses import dataclass, replace
from datetime import datetime
from itertools import pairwise

import numpy as np
from sklearn.metrics import roc_curve

from .pipeline import ScoredWindow, ThresholdPolicy, frames
from .state_machine import AlertState


@dataclass(frozen=True, slots=True)
class FalseAlertMetrics:
    alert_entries: int
    monitored_hours: float
    false_alerts_per_hour: float
    alert_time_fraction: float


@dataclass(frozen=True, slots=True)
class ThresholdSearchResult:
    policy: ThresholdPolicy
    metrics: FalseAlertMetrics
    target_false_alerts_per_hour: float
    target_met: bool


def binary_threshold(y, scores, *, midpoint=False):
    """Minimize the larger of FPR and FNR on the development split."""
    fpr, tpr, cuts = roc_curve(y, scores, drop_intermediate=False)
    i = 1 + int(np.argmin(np.maximum(fpr[1:], 1 - tpr[1:])))
    # Portable linear models fold the cut into their bias. Avoid rounding at ties.
    if midpoint and i + 1 < len(cuts):
        return float((cuts[i] + cuts[i + 1]) / 2)
    return float(cuts[i])


def policy_from_alert_threshold(alert: float, *, confirm_pair: bool = False) -> ThresholdPolicy:
    if not 0.045 < alert <= 1:
        raise ValueError("alert threshold must be above 0.045 and at most 1")
    watch = max(0.01, alert - 0.015)
    observe = max(0.0, alert - 0.045)
    release = max(0.0, observe - 0.05)
    return ThresholdPolicy(
        observe=observe,
        watch=watch,
        alert=alert,
        release=release,
        confirm_pair=confirm_pair,
        release_windows=2 if confirm_pair else 8,
    )


def false_alert_metrics(
    windows: Iterable[ScoredWindow],
    policy: ThresholdPolicy,
    *,
    stride_seconds: float | None = None,
) -> FalseAlertMetrics:
    if stride_seconds is None:
        stride_seconds = policy.stride_seconds
    if stride_seconds <= 0:
        raise ValueError("stride_seconds must be positive")
    records = list(windows)
    if not records:
        raise ValueError("normal validation windows are required")

    policy = replace(policy, stride_seconds=stride_seconds)
    # Union of stride intervals: parallel sensors count once, outages do not count.
    observed: dict[str, set[datetime]] = defaultdict(set)
    alarming: dict[str, set[datetime]] = defaultdict(set)
    alert_entries = 0
    for frame in frames(records, policy):
        observed[frame.session_id].add(frame.timestamp)
        alert_entries += frame.first_alert
        if frame.fused.state == AlertState.ALERT:
            alarming[frame.session_id].add(frame.timestamp)

    def seconds(by_session):
        total = 0.0
        for timestamps in by_session.values():
            total += stride_seconds + sum(
                min(stride_seconds, (b - a).total_seconds())
                for a, b in pairwise(sorted(timestamps))
            )
        return total

    monitored_seconds = seconds(observed)
    monitored_hours = monitored_seconds / 3600
    return FalseAlertMetrics(
        alert_entries=alert_entries,
        monitored_hours=monitored_hours,
        false_alerts_per_hour=alert_entries / monitored_hours,
        alert_time_fraction=seconds(alarming) / monitored_seconds,
    )


def tune_thresholds(
    normal_windows: Iterable[ScoredWindow],
    *,
    target_false_alerts_per_hour: float = 1.0,
    stride_seconds: float = 1.0,
    require_multiple: bool = False,
    confirm_pair: bool = False,
) -> ThresholdSearchResult:
    if not math.isfinite(target_false_alerts_per_hour) or target_false_alerts_per_hour < 0:
        raise ValueError("target_false_alerts_per_hour must be non-negative")
    windows = list(normal_windows)
    if not windows:
        raise ValueError("normal validation windows are required")

    best: ThresholdSearchResult | None = None
    for alert in np.linspace(0.90, 1.0, 101):
        policy = replace(
            policy_from_alert_threshold(float(alert), confirm_pair=confirm_pair),
            require_multiple=require_multiple,
            stride_seconds=stride_seconds,
        )
        metrics = false_alert_metrics(windows, policy, stride_seconds=stride_seconds)
        result = ThresholdSearchResult(
            policy=policy,
            metrics=metrics,
            target_false_alerts_per_hour=target_false_alerts_per_hour,
            target_met=metrics.false_alerts_per_hour <= target_false_alerts_per_hour,
        )
        if best is None or metrics.alert_entries <= best.metrics.alert_entries:
            best = result
        if result.target_met:
            return result
    if best is None:  # pragma: no cover - the fixed grid is never empty
        raise RuntimeError("threshold search produced no candidates")
    return best
