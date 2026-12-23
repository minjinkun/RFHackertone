"""Comparable normal-only model candidates with held-out score calibration."""

from __future__ import annotations

from typing import Protocol

import numpy as np
from numpy.typing import ArrayLike, NDArray
from sklearn.neighbors import LocalOutlierFactor
from sklearn.svm import OneClassSVM

from .dataset import FEATURE_NAMES
from .detector import CalibratedAnomalyDetector

FloatArray = NDArray[np.float64]
CANDIDATE_NAMES = (
    "robust",
    "isolation_forest",
    "ensemble",
    "one_class_svm",
    "lof",
)


class CandidateDetector(Protocol):
    def fit(self, training: ArrayLike, calibration: ArrayLike) -> CandidateDetector: ...

    def score_samples(self, values: ArrayLike) -> FloatArray: ...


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

    @staticmethod
    def _percentiles(values: FloatArray, reference: FloatArray) -> FloatArray:
        ranks = np.searchsorted(reference, values, side="right")
        return np.clip((ranks + 1) / (reference.size + 1), 0.0, 1.0)

    def fit(self, training: ArrayLike, calibration: ArrayLike) -> CalibratedNoveltyDetector:
        train = self._matrix(training)
        calibrate = self._matrix(calibration)
        if train.shape[0] < 20 or calibrate.shape[0] < 10:
            raise ValueError("at least 20 training and 10 calibration windows are required")

        self._median = np.median(train, axis=0)
        mad = np.median(np.abs(train - self._median), axis=0)
        self._scale = np.maximum(1.4826 * mad, 1e-6)
        scaled_train = (train - self._median) / self._scale

        if self.kind == "one_class_svm":
            self._estimator = OneClassSVM(kernel="rbf", gamma="scale", nu=0.05)
        else:
            neighbors = min(20, train.shape[0] - 1)
            self._estimator = LocalOutlierFactor(n_neighbors=neighbors, novelty=True)
        self._estimator.fit(scaled_train)
        self._calibration = np.sort(self._raw_scores(calibrate))
        return self

    def _raw_scores(self, values: ArrayLike) -> FloatArray:
        if self._median is None or self._scale is None or self._estimator is None:
            raise RuntimeError("detector is not fitted")
        matrix = self._matrix(values)
        scaled = (matrix - self._median) / self._scale
        return np.asarray(-self._estimator.score_samples(scaled), dtype=np.float64)

    def score_samples(self, values: ArrayLike) -> FloatArray:
        if self._calibration is None:
            raise RuntimeError("detector is not fitted")
        return self._percentiles(self._raw_scores(values), self._calibration)


def build_candidate(name: str, *, random_state: int = 42) -> CandidateDetector:
    if name == "robust":
        return CalibratedAnomalyDetector(random_state=random_state, ensemble_weight=1.0)
    if name == "isolation_forest":
        return CalibratedAnomalyDetector(random_state=random_state, ensemble_weight=0.0)
    if name == "ensemble":
        return CalibratedAnomalyDetector(random_state=random_state, ensemble_weight=0.5)
    if name in {"one_class_svm", "lof"}:
        return CalibratedNoveltyDetector(name)
    raise ValueError(f"unknown candidate {name}; choose from {', '.join(CANDIDATE_NAMES)}")
