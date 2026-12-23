"""Choose a policy on normal tuning data and measure fused alerts on separate windows."""

from __future__ import annotations

from collections import defaultdict
from collections.abc import Iterable, Sequence
from dataclasses import asdict, dataclass, replace
from datetime import timedelta
from itertools import groupby, pairwise
from pathlib import Path

import numpy as np
from sklearn.metrics import average_precision_score, roc_auc_score

from .candidates import CANDIDATE_NAMES
from .dataset import BASELINE_PHASES, FeatureRecord
from .pipeline import ScoredWindow, ThresholdPolicy, frames
from .registry import ChannelModelRegistry
from .state_machine import AlertStateMachine
from .thresholds import (
    FalseAlertMetrics,
    ThresholdSearchResult,
    false_alert_metrics,
    policy_from_alert_threshold,
    tune_thresholds,
)


@dataclass(frozen=True, slots=True)
class Episode:
    session_id: str
    band_name: str
    scenario: str | None
    started_at: str
    delay_seconds: float | None


@dataclass(frozen=True, slots=True)
class EventMetrics:
    normal: FalseAlertMetrics
    episodes: tuple[Episode, ...]
    event_recall: float | None
    mean_delay_seconds: float | None


@dataclass(frozen=True, slots=True)
class CandidateEvaluation:
    name: str
    baseline: str
    channel_count: int
    normal_validation_windows: int
    anomaly_windows: int
    normal_score_p99: float
    anomaly_score_median: float | None
    roc_auc: float | None
    average_precision: float | None
    alert_window_recall: float | None
    threshold_search: ThresholdSearchResult
    validation: EventMetrics

    def to_dict(self) -> dict[str, object]:
        return asdict(self)

    def selection_rank(self) -> tuple | None:
        """Rank using development data alone, before any held-out assessment."""
        search = self.threshold_search
        measured = self.validation
        rate = measured.normal.false_alerts_per_hour
        if (
            not search.target_met
            or rate > search.target_false_alerts_per_hour
            or not measured.event_recall
        ):
            return None
        return (
            measured.event_recall,
            -rate,
            -measured.normal.alert_time_fraction,
            -measured.mean_delay_seconds,
            self.average_precision,
            self.roc_auc,
        )


@dataclass(frozen=True, slots=True)
class ComparisonReport:
    candidates: tuple[CandidateEvaluation, ...]
    recommended_candidate: str | None
    recommendation_reason: str
    recommended_baseline: str | None
    recommended_policy: ThresholdPolicy | None

    def to_dict(self) -> dict[str, object]:
        return asdict(self)


def _labels(records: Sequence[FeatureRecord]):
    normal = [r for r in records if r.phase == "VALIDATION_NORMAL" and r.ground_truth == "NORMAL"]
    anomalies = [
        r for r in records if r.phase == "INJECTED_ANOMALY" and r.ground_truth == "ANOMALY"
    ]
    if not normal:
        raise ValueError("VALIDATION_NORMAL windows are required")
    if {r.channel_key for r in anomalies} - {r.channel_key for r in normal}:
        raise ValueError("each anomaly channel needs normal validation data")
    by_channel = defaultdict(list)
    for r in normal + anomalies:
        by_channel[r.channel_key].append(r)
    for rows in by_channel.values():
        rows.sort(key=lambda r: r.timestamp)
        for a, b in pairwise(rows):
            if a.timestamp == b.timestamp or (
                a.phase != b.phase
                and (b.timestamp - a.timestamp).total_seconds() < a.window_seconds
            ):
                raise ValueError("overlapping evaluation observations")
    return normal, anomalies


def _check_history(rows: list[FeatureRecord], stride: float) -> None:
    """Exclude normal runs too fragmented to exercise even one full alert history."""
    previous = {}
    counts = defaultdict(int)
    covered = set()
    for r in sorted(rows, key=lambda r: r.timestamp):
        key = r.session_id, r.channel_key
        if key in previous and (r.timestamp - previous[key]).total_seconds() > 1.5 * stride:
            counts[key] = 0
        previous[key] = r.timestamp
        counts[key] += 1
        if counts[key] >= AlertStateMachine.ALERT_WINDOWS:
            covered.add(r.channel_key)
    missing = {r.channel_key for r in rows} - covered
    if missing:
        raise ValueError(f"insufficient continuous normal history for {sorted(missing)}")


def _split_normal(rows: list[FeatureRecord], stride: float):
    # Use a whole final session when possible. Otherwise purge overlapping windows.
    rows = sorted(rows, key=lambda r: r.timestamp)
    last_session = rows[-1].session_id
    boundary = next(r.timestamp for r in rows if r.session_id == last_session)
    if boundary == rows[0].timestamp:
        boundary = rows[len(rows) // 2].timestamp
    tuning = [r for r in rows if r.timestamp + timedelta(seconds=r.window_seconds) <= boundary]
    validation = [r for r in rows if r.timestamp >= boundary]
    channels = {r.channel_key for r in rows}
    for part in (tuning, validation):
        if {r.channel_key for r in part} != channels:
            raise ValueError("need separate normal tuning and validation windows for each channel")
        _check_history(part, stride)
    return tuning, validation


def _score(registry, rows):
    for r in rows:
        if r.channel_key not in registry.baseline_end:
            raise ValueError(f"channel without baseline: {r.channel_key}")
        if r.timestamp < registry.baseline_end[r.channel_key]:
            raise ValueError("evaluation windows must follow baseline without overlap")
    return [w for w, _ in registry.score_batch(rows)]


def _event_metrics(
    normal: list[ScoredWindow],
    anomalies: list[ScoredWindow],
    scenarios: dict[str, str | None],
    policy: ThresholdPolicy,
) -> EventMetrics:
    metrics = false_alert_metrics(normal, policy, stride_seconds=policy.stride_seconds)
    episodes = []

    # A controlled trial is a contiguous interval within a session/band/scenario.
    def key(w):
        return w.session_id, w.band_name, scenarios[w.sample_id]

    ordered = sorted(anomalies, key=lambda w: (w.session_id, w.band_name, w.timestamp))

    def measure(rows):
        first = rows[0]
        alarm = next((f for f in frames(rows, policy) if f.first_alert), None)
        delay = (alarm.timestamp - first.timestamp).total_seconds() if alarm else None
        episodes.append(Episode(*key(first), first.timestamp.isoformat(), delay))

    for _, group in groupby(ordered, key=key):
        rows = []
        for w in group:
            if (
                rows
                and (w.timestamp - rows[-1].timestamp).total_seconds() > 1.5 * policy.stride_seconds
            ):
                measure(rows)
                rows = []
            rows.append(w)
        measure(rows)
    delays = [e.delay_seconds for e in episodes if e.delay_seconds is not None]
    return EventMetrics(
        metrics,
        tuple(episodes),
        len(delays) / len(episodes) if episodes else None,
        float(np.mean(delays)) if delays else None,
    )


def _can_corroborate(windows: list[ScoredWindow], policy: ThresholdPolicy) -> bool:
    """Check timing only. Every normal session and band needs a possible joint alert."""
    sensors = defaultdict(set)
    for w in windows:
        sensors[w.session_id, w.band_name].add(w.sensor_id)
    if not sensors or any(len(ids) < 2 for ids in sensors.values()):
        return False
    strict = replace(policy, require_multiple=True)
    maximal = (replace(w, score=1.0) for w in windows)
    supported = {(f.session_id, f.band_name) for f in frames(maximal, strict) if f.first_alert}
    return supported == sensors.keys()


def assess(registry: ChannelModelRegistry, records: Sequence[FeatureRecord]) -> EventMetrics:
    """Evaluate a frozen artifact without selecting another threshold or model."""
    normal, anomalies = _labels(records)
    _check_history(normal, registry.policy.stride_seconds)
    if registry.selection_end and any(
        r.timestamp < registry.selection_end for r in normal + anomalies
    ):
        raise ValueError("test windows must follow model selection")
    scored = _score(registry, normal)
    if registry.policy.require_multiple and not _can_corroborate(scored, registry.policy):
        raise ValueError("not enough simultaneous normal observations for multi-sensor alerts")
    return _event_metrics(
        scored,
        _score(registry, anomalies),
        {r.sample_id: r.scenario for r in anomalies},
        registry.policy,
    )


def _compare_policies(
    registry, tuning, validation, anomalies, target, stride, *, require_multiple=None
):
    tune = _score(registry, tuning)
    normal = _score(registry, validation)
    injected = _score(registry, anomalies)
    normal_scores = [w.score for w in normal]
    anomaly_scores = [w.score for w in injected]
    auc = precision = median = None
    if injected:
        labels = [0] * len(normal) + [1] * len(injected)
        scores = normal_scores + anomaly_scores
        auc = float(roc_auc_score(labels, scores))
        precision = float(average_precision_score(labels, scores))
        median = float(np.median(anomaly_scores))
    timing = replace(registry.policy, stride_seconds=stride)
    multiple = (
        require_multiple is not False
        and _can_corroborate(tune, timing)
        and _can_corroborate(normal, timing)
    )
    if require_multiple and not multiple:
        raise ValueError("not enough simultaneous normal observations for multi-sensor alerts")
    policies = [False, True] if multiple else [False]
    if require_multiple is not None:
        policies = [require_multiple]
    for strict in policies:
        if registry.candidate == "fixed":
            # A binary score needs no percentile search. All temporal rules still apply.
            policy = replace(
                policy_from_alert_threshold(0.995), require_multiple=strict, stride_seconds=stride
            )
            metrics = false_alert_metrics(tune, policy)
            search = ThresholdSearchResult(
                policy, metrics, target, metrics.false_alerts_per_hour <= target
            )
        else:
            search = tune_thresholds(
                tune,
                target_false_alerts_per_hour=target,
                stride_seconds=stride,
                require_multiple=strict,
                confirm_pair=registry.policy.confirm_pair,
            )
        events = _event_metrics(
            normal, injected, {r.sample_id: r.scenario for r in anomalies}, search.policy
        )
        recall = (
            float(np.mean(np.asarray(anomaly_scores) >= search.policy.alert)) if injected else None
        )
        yield CandidateEvaluation(
            registry.candidate,
            registry.baseline,
            len(registry.channel_keys),
            len(normal),
            len(injected),
            float(np.quantile(normal_scores, 0.99)),
            median,
            auc,
            precision,
            recall,
            search,
            events,
        )


def compare_candidates(
    records: Iterable[FeatureRecord],
    *,
    candidate_names: Sequence[str] = CANDIDATE_NAMES,
    baselines: Sequence[str] = ("pooled",),
    calibration_fraction: float = 0.25,
    random_state: int = 42,
    target_false_alerts_per_hour: float = 1.0,
    stride_seconds: float = 1.0,
    save_best: str | Path | None = None,
) -> ComparisonReport:
    if not candidate_names or not baselines:
        raise ValueError("at least one candidate and baseline are required")
    rows = list(records)
    normal, anomalies = _labels(rows)
    tuning, validation = _split_normal(normal, stride_seconds)
    training = [r for r in rows if r.phase in BASELINE_PHASES]
    results = []
    best = None
    winner = None
    best_rank = None
    for baseline in baselines:
        for name in candidate_names:
            registry = ChannelModelRegistry(
                candidate=name, baseline=baseline, model_version=f"rf-{name}-{baseline}-0.2.0"
            )
            registry.fit(
                training,
                calibration_fraction=calibration_fraction,
                random_state=random_state,
                stride_seconds=stride_seconds,
            )
            for result in _compare_policies(
                registry,
                tuning,
                validation,
                anomalies,
                target_false_alerts_per_hour,
                stride_seconds,
            ):
                results.append(result)
                rank = result.selection_rank()
                if rank is None:
                    continue
                if best_rank is None or rank > best_rank:
                    best_rank = rank
                    best = result
                    winner = registry
    if best is None:
        reason = (
            "통제된 이상 데이터가 없어 후보를 선택하지 않음"
            if not anomalies
            else "오탐 목표를 충족하면서 이상 이벤트를 탐지한 후보가 없음"
        )
        return ComparisonReport(tuple(results), None, reason, None, None)
    winner.policy = best.threshold_search.policy
    winner.selection_end = max(
        r.timestamp + timedelta(seconds=r.window_seconds) for r in normal + anomalies
    )
    if save_best is not None:
        winner.save(save_best)
    return ComparisonReport(
        tuple(results),
        best.name,
        "오탐 목표를 충족한 후보 중 이벤트 탐지율, 시간당 오탐, 경고 시간 비율, 탐지 지연 순으로 비교함",
        best.baseline,
        winner.policy,
    )
