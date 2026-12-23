"""Comparable normal-only model candidates with held-out score calibration."""

from __future__ import annotations

from typing import Protocol

import numpy as np
from numpy.typing import ArrayLike, NDArray
from sklearn.neighbors import LocalOutlierFactor
from sklearn.svm import OneClassSVM

from .dataset import FEATURE_NAMES
from .detector import CalibratedAnomalyDetector, ScoreExplanation, percentiles, robust_scale

FloatArray = NDArray[np.float64]
CANDIDATE_NAMES = (
    "robust",
    "isolation_forest",
    "ensemble",
    "one_class_svm",
    "lof",
)
AVAILABLE_CANDIDATES = (*CANDIDATE_NAMES, "lstm", "persistence")
FIXED_LIMITS = {"mean_rssi_dbm": -50.0, "occupancy_ratio": 0.70, "burst_count": 15}
_OCCUPANCY_IDX = FEATURE_NAMES.index("occupancy_ratio")
_ACTIVE_IDX = FEATURE_NAMES.index("active_bin_ratio")
_FIXED_CHECKS = tuple((FEATURE_NAMES.index(name), limit) for name, limit in FIXED_LIMITS.items())


class CandidateDetector(Protocol):
    def fit(self, training: ArrayLike, calibration: ArrayLike) -> CandidateDetector: ...

    def score_samples(self, values: ArrayLike) -> FloatArray: ...

    def explain(self, values: ArrayLike, *, top_k: int = 3) -> list[ScoreExplanation]: ...


class PersistenceDetector:
    """One-sided occupancy duty ranks for the adaptive spectrum front end."""

    @staticmethod
    def duty(values: ArrayLike) -> FloatArray:
        matrix = CalibratedAnomalyDetector._matrix(values)
        occupied = matrix[:, _OCCUPANCY_IDX]
        active = matrix[:, _ACTIVE_IDX]
        if np.any((occupied < 0) | (occupied > active) | (active > 1)):
            raise ValueError("expected 0 <= occupancy_ratio <= active_bin_ratio <= 1")
        # An empty measured mask has no active time.
        return np.divide(occupied, active, out=np.zeros_like(occupied), where=active > 0)

    def fit(self, training: ArrayLike, calibration: ArrayLike) -> PersistenceDetector:
        self.baseline = np.sort(self.duty(training))
        self.recent = np.sort(self.duty(calibration))
        if len(self.baseline) < 20 or len(self.recent) < 10:
            raise ValueError("persistence needs at least 20 train and 10 calibration windows")
        return self

    def score_samples(self, values: ArrayLike) -> FloatArray:
        duty = self.duty(values)
        # Give recent calibration and the longer baseline equal weight. A small
        # calibration sample alone cannot separate the upper tail from ties.
        return (percentiles(duty, self.baseline) + percentiles(duty, self.recent)) / 2

    def explain(self, values: ArrayLike, *, top_k: int = 3) -> list[ScoreExplanation]:
        names = ("occupancy_ratio", "active_bin_ratio")
        return [
            ScoreExplanation(float(s), names[: max(1, top_k)], None, None)
            for s in self.score_samples(values)
        ]


class FixedRule:
    """A prespecified OR rule. Neither fitting nor calibration changes the cutoffs."""

    def fit(self, training: ArrayLike, calibration: ArrayLike) -> FixedRule:
        return self

    def _triggers(self, values: ArrayLike) -> NDArray[np.bool_]:
        matrix = CalibratedAnomalyDetector._matrix(values)
        return np.column_stack([matrix[:, idx] > limit for idx, limit in _FIXED_CHECKS])

    def score_samples(self, values: ArrayLike) -> FloatArray:
        return self._triggers(values).any(axis=1).astype(float)

    def explain(self, values: ArrayLike, *, top_k: int = 3) -> list[ScoreExplanation]:
        results = []
        for hits in self._triggers(values):
            names = tuple(name for name, hit in zip(FIXED_LIMITS, hits, strict=True) if hit)
            features = names or tuple(FIXED_LIMITS)
            results.append(
                ScoreExplanation(float(bool(names)), features[: max(1, top_k)], None, None)
            )
        return results


class ZScoreRule:
    """Maximum absolute feature Z-score, calibrated on a disjoint normal interval."""

    def fit(self, training: ArrayLike, calibration: ArrayLike) -> ZScoreRule:
        train = CalibratedAnomalyDetector._matrix(training)
        if len(train) < 20 or len(calibration) < 10:
            raise ValueError("at least 20 training and 10 calibration windows are required")
        self.mean = np.mean(train, axis=0)
        std = np.std(train, axis=0)
        self.scale = np.where(std > 1e-6, std, 1.0)
        self.reference = np.sort(self._deviations(calibration).max(axis=1))
        return self

    def _deviations(self, values: ArrayLike) -> FloatArray:
        matrix = CalibratedAnomalyDetector._matrix(values)
        return np.abs((matrix - self.mean) / self.scale)

    def score_samples(self, values: ArrayLike) -> FloatArray:
        return percentiles(self._deviations(values).max(axis=1), self.reference)

    def explain(self, values: ArrayLike, *, top_k: int = 3) -> list[ScoreExplanation]:
        deviations = self._deviations(values)
        scores = percentiles(deviations.max(axis=1), self.reference)
        return [
            ScoreExplanation(
                float(score),
                tuple(FEATURE_NAMES[i] for i in np.argsort(row)[::-1][: max(1, top_k)]),
                None,
                None,
            )
            for row, score in zip(deviations, scores, strict=True)
        ]


class CalibratedNoveltyDetector:
    """Calibrate One-Class SVM or novelty LOF against held-out normal data."""

    def __init__(self, kind: str) -> None:
        if kind not in {"one_class_svm", "lof"}:
            raise ValueError(f"unsupported novelty detector {kind}")
        self.kind = kind
        self._median: FloatArray | None = None
        self._scale: FloatArray | None = None
        self._calibration: FloatArray | None = None
        self._estimator: OneClassSVM | LocalOutlierFactor | None = None

    @staticmethod
    def _matrix(values: ArrayLike) -> FloatArray:
        matrix = np.asarray(values, dtype=np.float64)
        if matrix.ndim != 2 or matrix.shape[1] != len(FEATURE_NAMES):
            raise ValueError(f"expected matrix with {len(FEATURE_NAMES)} features")
        if not np.isfinite(matrix).all():
            raise ValueError("feature matrix contains NaN or Infinity")
        return matrix

    def fit(self, training: ArrayLike, calibration: ArrayLike) -> CalibratedNoveltyDetector:
        train = self._matrix(training)
        calibrate = self._matrix(calibration)
        if train.shape[0] < 20 or calibrate.shape[0] < 10:
            raise ValueError("at least 20 training and 10 calibration windows are required")

        self._median = np.median(train, axis=0)
        self._scale = robust_scale(train, self._median)
        scaled_train = (train - self._median) / self._scale

        if self.kind == "one_class_svm":
            self._estimator = OneClassSVM(kernel="rbf", gamma="scale", nu=0.05)
        else:
            neighbors = min(20, train.shape[0] - 1)
            self._estimator = LocalOutlierFactor(n_neighbors=neighbors, novelty=True)
        self._estimator.fit(scaled_train)
        self._calibration = np.sort(self._raw_scores(calibrate))
        return self

    def _scaled(self, values: ArrayLike) -> FloatArray:
        if self._median is None or self._scale is None or self._estimator is None:
            raise RuntimeError("detector is not fitted")
        return (self._matrix(values) - self._median) / self._scale

    def _raw_scores_from_scaled(self, scaled: FloatArray) -> FloatArray:
        assert self._estimator is not None
        return np.asarray(-self._estimator.score_samples(scaled), dtype=np.float64)

    def _raw_scores(self, values: ArrayLike) -> FloatArray:
        return self._raw_scores_from_scaled(self._scaled(values))

    def score_samples(self, values: ArrayLike) -> FloatArray:
        if self._calibration is None:
            raise RuntimeError("detector is not fitted")
        return percentiles(self._raw_scores(values), self._calibration)

    def explain(self, values: ArrayLike, *, top_k: int = 3) -> list[ScoreExplanation]:
        if self._calibration is None:
            raise RuntimeError("detector is not fitted")
        scaled = self._scaled(values)
        scores = percentiles(self._raw_scores_from_scaled(scaled), self._calibration)
        deviations = np.abs(scaled)
        limit = max(1, top_k)
        return [
            ScoreExplanation(
                float(score),
                tuple(FEATURE_NAMES[i] for i in np.argsort(row)[::-1][:limit]),
                None,
                None,
            )
            for row, score in zip(deviations, scores, strict=True)
        ]


def build_candidate(name: str, *, random_state: int = 42) -> CandidateDetector:
    if name == "lstm":
        try:
            from .lstm import LSTMDetector
        except ModuleNotFoundError as exc:
            if exc.name != "torch":
                raise
            raise ValueError("LSTM requires PyTorch. Install rfhackertone[lstm].") from exc
        return LSTMDetector(random_state)
    if name == "persistence":
        return PersistenceDetector()
    if name == "fixed":
        return FixedRule()
    if name == "zscore":
        return ZScoreRule()
    if name == "robust":
        return CalibratedAnomalyDetector(random_state=random_state, ensemble_weight=1.0)
    if name == "isolation_forest":
        return CalibratedAnomalyDetector(random_state=random_state, ensemble_weight=0.0)
    if name == "ensemble":
        return CalibratedAnomalyDetector(random_state=random_state, ensemble_weight=0.5)
    if name in {"one_class_svm", "lof"}:
        return CalibratedNoveltyDetector(name)
    raise ValueError(f"unknown candidate {name}")
