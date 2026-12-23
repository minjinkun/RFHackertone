"""Paired comparison of rules and ML with a common alert policy and future test data."""

from __future__ import annotations

import math
from collections.abc import Sequence
from dataclasses import dataclass
from datetime import timedelta

from .candidates import CANDIDATE_NAMES, FIXED_LIMITS
from .dataset import FeatureRecord, baseline_records
from .evaluation import (
    CandidateEvaluation,
    EventMetrics,
    _compare_policies,
    _labels,
    _split_normal,
    assess,
)
from .registry import BASELINES, ChannelModelRegistry

RULES = ("fixed", "zscore", "robust")
METHODS = ("fixed", "zscore", *CANDIDATE_NAMES)


@dataclass(frozen=True)
class Result:
    development: CandidateEvaluation
    test: EventMetrics
    representative: bool
    test_target_met: bool

    @property
    def name(self):
        return self.development.name

    @property
    def group(self):
        return "rules" if self.name in RULES else "ml"


@dataclass(frozen=True)
class Benchmark:
    source: str
    baseline: str
    target_per_hour: float
    require_multiple: bool
    stride_seconds: float
    fixed_limits: dict[str, float]
    selection_end: str
    results: tuple[Result, ...]
    recall_delta_pp: float | None


def benchmark(
    development: Sequence[FeatureRecord],
    test: Sequence[FeatureRecord],
    *,
    source: str,
    baseline: str = "pooled",
    target_per_hour: float = 1.0,
    stride_seconds: float = 1.0,
    require_multiple: bool = False,
) -> Benchmark:
    if source not in {"real", "synthetic", "unknown"} or baseline not in BASELINES:
        raise ValueError("invalid data source or baseline")
    if not math.isfinite(target_per_hour) or target_per_hour < 0:
        raise ValueError("target must be finite and non-negative")
    if not math.isfinite(stride_seconds) or stride_seconds <= 0:
        raise ValueError("stride must be finite and positive")
    normal, injected = _labels(development)
    test_normal, test_injected = _labels(test)
    if not injected or not test_injected:
        raise ValueError("both files need labeled INJECTED_ANOMALY windows")
    tuning, validation = _split_normal(normal, stride_seconds)
    training = baseline_records(development)
    cutoff = max(
        r.timestamp + timedelta(seconds=r.window_seconds) for r in normal + injected + training
    )
    if any(r.timestamp < cutoff for r in test_normal + test_injected):
        raise ValueError("test observations must follow development without overlap")
    if {r.channel_key for r in normal} != {r.channel_key for r in test_normal}:
        raise ValueError("normal development and test channels must match")
    for rows in (normal + injected, test_normal + test_injected):
        labels = {}
        for r in rows:
            key = r.session_id, r.band_name, r.timestamp
            if labels.setdefault(key, (r.phase, r.scenario)) != (r.phase, r.scenario):
                raise ValueError("sensors disagree on phase or scenario for the same observation")

    results = []
    ranks = {}
    for name in METHODS:
        registry = ChannelModelRegistry(candidate=name, baseline=baseline).fit(training)
        (dev,) = _compare_policies(
            registry,
            tuning,
            validation,
            injected,
            target_per_hour,
            stride_seconds,
            require_multiple=require_multiple,
        )
        rank = dev.selection_rank()
        if rank is not None:
            ranks[name] = rank
        registry.policy = dev.threshold_search.policy
        registry.selection_end = cutoff
        measured = assess(registry, test)
        results.append((dev, measured))

    # Only development ranks can pick the two methods used for the headline comparison.
    selected = set()
    for is_rule in (True, False):
        eligible = [n for n in ranks if (n in RULES) == is_rule]
        if eligible:
            selected.add(max(eligible, key=ranks.__getitem__))
    rows = tuple(
        Result(
            dev,
            metrics,
            dev.name in selected,
            metrics.normal.false_alerts_per_hour <= target_per_hour,
        )
        for dev, metrics in results
    )
    recalls = {r.group: r.test.event_recall for r in rows if r.representative and r.test_target_met}
    delta = 100 * (recalls["ml"] - recalls["rules"]) if len(recalls) == 2 else None
    return Benchmark(
        source,
        baseline,
        target_per_hour,
        require_multiple,
        stride_seconds,
        dict(FIXED_LIMITS),
        cutoff.isoformat(),
        rows,
        delta,
    )
