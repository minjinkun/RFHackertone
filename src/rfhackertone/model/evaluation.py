"""Compare model candidates without mixing baseline, calibration, and validation windows."""

from __future__ import annotations

from collections import defaultdict
from collections.abc import Iterable, Sequence
from dataclasses import asdict, dataclass

import numpy as np
from sklearn.metrics import average_precision_score, roc_auc_score

from .candidates import CANDIDATE_NAMES, CandidateDetector, build_candidate
from .dataset import BASELINE_PHASES, FeatureRecord
from .thresholds import ScoredWindow, ThresholdSearchResult, tune_thresholds


@dataclass(frozen=True, slots=True)
class CandidateEvaluation:
    name: str
    channel_count: int
    normal_validation_windows: int
    anomaly_windows: int
    normal_score_p99: float
    anomaly_score_median: float | None
    roc_auc: float | None
    average_precision: float | None
    alert_window_recall: float | None
    threshold_search: ThresholdSearchResult

    def to_dict(self) -> dict[str, object]:
        return asdict(self)


@dataclass(frozen=True, slots=True)
class ComparisonReport:
    candidates: tuple[CandidateEvaluation, ...]
    recommended_candidate: str | None
    recommendation_reason: str

    def to_dict(self) -> dict[str, object]:
        return {
            "candidates": [candidate.to_dict() for candidate in self.candidates],
            "recommended_candidate": self.recommended_candidate,
            "recommendation_reason": self.recommendation_reason,
        }


def _partition(
    records: Iterable[FeatureRecord],
) -> tuple[
    dict[tuple[str, str], list[FeatureRecord]],
    dict[tuple[str, str], list[FeatureRecord]],
    dict[tuple[str, str], list[FeatureRecord]],
]:
    baseline: dict[tuple[str, str], list[FeatureRecord]] = defaultdict(list)
    normal_validation: dict[tuple[str, str], list[FeatureRecord]] = defaultdict(list)
    anomalies: dict[tuple[str, str], list[FeatureRecord]] = defaultdict(list)
    for record in records:
        if record.phase in BASELINE_PHASES and record.ground_truth == "NORMAL":
            baseline[record.channel_key].append(record)
        elif record.phase == "VALIDATION_NORMAL" and record.ground_truth == "NORMAL":
            normal_validation[record.channel_key].append(record)
        elif record.phase == "INJECTED_ANOMALY" and record.ground_truth == "ANOMALY":
            anomalies[record.channel_key].append(record)
    return baseline, normal_validation, anomalies


def _fit_channels(
    baseline: dict[tuple[str, str], list[FeatureRecord]],
    name: str,
    *,
    calibration_fraction: float,
    random_state: int,
) -> dict[tuple[str, str], CandidateDetector]:
    detectors: dict[tuple[str, str], CandidateDetector] = {}
    for channel_key, records in sorted(baseline.items()):
        ordered = sorted(records, key=lambda record: record.timestamp)
        split_at = int(len(ordered) * (1 - calibration_fraction))
        training = ordered[:split_at]
        calibration = ordered[split_at:]
        if len(training) < 20 or len(calibration) < 10:
            raise ValueError(
                f"channel {channel_key} needs at least 20 training and 10 calibration windows"
            )
        detector = build_candidate(name, random_state=random_state)
        detector.fit(
            [record.features for record in training],
            [record.features for record in calibration],
        )
        detectors[channel_key] = detector
    return detectors


def _evaluate_candidate(
    name: str,
    baseline: dict[tuple[str, str], list[FeatureRecord]],
    normal_validation: dict[tuple[str, str], list[FeatureRecord]],
    anomalies: dict[tuple[str, str], list[FeatureRecord]],
    *,
    calibration_fraction: float,
    random_state: int,
    target_false_alerts_per_hour: float,
    stride_seconds: float,
) -> CandidateEvaluation:
    detectors = _fit_channels(
        baseline,
        name,
        calibration_fraction=calibration_fraction,
        random_state=random_state,
    )
    missing = set(normal_validation) - set(detectors)
    if missing:
        raise ValueError(
            f"normal validation contains channels without baselines: {sorted(missing)}"
        )
    missing_anomaly = set(anomalies) - set(detectors)
    if missing_anomaly:
        raise ValueError(
            f"anomaly data contains channels without baselines: {sorted(missing_anomaly)}"
        )

    normal_windows: list[ScoredWindow] = []
    normal_scores: list[float] = []
    anomaly_scores: list[float] = []
    for channel_key, records in normal_validation.items():
        detector = detectors[channel_key]
        ordered = sorted(records, key=lambda record: record.timestamp)
        scores = detector.score_samples([record.features for record in ordered])
        for record, score in zip(ordered, scores, strict=True):
            numeric_score = float(score)
            normal_scores.append(numeric_score)
            normal_windows.append(
                ScoredWindow(
                    timestamp=record.timestamp,
                    session_id=record.session_id,
                    sensor_id=record.sensor_id,
                    band_name=record.band_name,
                    score=numeric_score,
                )
            )

    if not normal_windows:
        raise ValueError("VALIDATION_NORMAL windows are required for threshold tuning")
    for channel_key, records in anomalies.items():
        detector = detectors[channel_key]
        scores = detector.score_samples([record.features for record in records])
        anomaly_scores.extend(float(score) for score in scores)

    threshold_search = tune_thresholds(
        normal_windows,
        target_false_alerts_per_hour=target_false_alerts_per_hour,
        stride_seconds=stride_seconds,
    )
    if anomaly_scores:
        labels = np.concatenate(
            [np.zeros(len(normal_scores), dtype=int), np.ones(len(anomaly_scores), dtype=int)]
        )
        scores = np.asarray(normal_scores + anomaly_scores)
        roc_auc = float(roc_auc_score(labels, scores))
        average_precision = float(average_precision_score(labels, scores))
        alert_window_recall = float(
            np.mean(np.asarray(anomaly_scores) >= threshold_search.policy.alert)
        )
        anomaly_median = float(np.median(anomaly_scores))
    else:
        roc_auc = None
        average_precision = None
        alert_window_recall = None
        anomaly_median = None

    return CandidateEvaluation(
        name=name,
        channel_count=len(detectors),
        normal_validation_windows=len(normal_scores),
        anomaly_windows=len(anomaly_scores),
        normal_score_p99=float(np.quantile(normal_scores, 0.99)),
        anomaly_score_median=anomaly_median,
        roc_auc=roc_auc,
        average_precision=average_precision,
        alert_window_recall=alert_window_recall,
        threshold_search=threshold_search,
    )


def compare_candidates(
    records: Iterable[FeatureRecord],
    *,
    candidate_names: Sequence[str] = CANDIDATE_NAMES,
    calibration_fraction: float = 0.25,
    random_state: int = 42,
    target_false_alerts_per_hour: float = 1.0,
    stride_seconds: float = 1.0,
) -> ComparisonReport:
    if not candidate_names:
        raise ValueError("at least one candidate is required")
    baseline, normal_validation, anomalies = _partition(records)
    if not baseline:
        raise ValueError("normal baseline windows are required")

    evaluations = tuple(
        _evaluate_candidate(
            name,
            baseline,
            normal_validation,
            anomalies,
            calibration_fraction=calibration_fraction,
            random_state=random_state,
            target_false_alerts_per_hour=target_false_alerts_per_hour,
            stride_seconds=stride_seconds,
        )
        for name in candidate_names
    )
    measured = [candidate for candidate in evaluations if candidate.roc_auc is not None]
    if not measured:
        return ComparisonReport(
            candidates=evaluations,
            recommended_candidate=None,
            recommendation_reason="통제된 이상 데이터가 없어 후보를 자동 선택하지 않음",
        )

    eligible = [candidate for candidate in measured if candidate.threshold_search.target_met]
    pool = eligible or measured
    selected = max(
        pool,
        key=lambda candidate: (
            candidate.roc_auc or 0.0,
            candidate.average_precision or 0.0,
            candidate.alert_window_recall or 0.0,
            -candidate.threshold_search.metrics.false_alerts_per_hour,
        ),
    )
    reason = (
        "목표 오탐률을 만족한 후보 중 ROC-AUC, 평균 정밀도와 경고 임계값 재현율을 비교함"
        if eligible
        else "목표 오탐률을 만족한 후보가 없어 분리 성능이 가장 높은 후보를 임시 선택함"
    )
    return ComparisonReport(
        candidates=evaluations,
        recommended_candidate=selected.name,
        recommendation_reason=reason,
    )
