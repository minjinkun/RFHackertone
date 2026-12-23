"""Robust statistics and Isolation Forest ensemble for normal-only training."""

from __future__ import annotations

from dataclasses import dataclass

import numpy as np
from numpy.typing import ArrayLike, NDArray
from sklearn.ensemble import IsolationForest

from .dataset import FEATURE_NAMES

FloatArray = NDArray[np.float64]


def percentiles(values: FloatArray, reference: FloatArray) -> FloatArray:
    """Mid-distribution ranks keep repeated normal measurements near the middle."""
    left = np.searchsorted(reference, values, side="left")
    right = np.searchsorted(reference, values, side="right")
    return (left + right) / (2 * reference.size)


def robust_scale(train: FloatArray, median: FloatArray) -> FloatArray:
    mad = np.median(np.abs(train - median), axis=0)
    # Discrete features (especially burst_count) often have zero MAD.
    scale = np.where(mad > 0, 1.4826 * mad, np.std(train, axis=0))
    return np.where(scale > 1e-6, scale, 1.0)


@dataclass(frozen=True, slots=True)
class ScoreExplanation:
    anomaly_score: float
    strongest_features: tuple[str, ...]
    robust_percentile: float | None
    isolation_percentile: float | None


class CalibratedAnomalyDetector:
    """Normal-only detector whose output is calibrated on held-out normal windows."""

    def __init__(self, *, random_state: int = 42, ensemble_weight: float = 0.5) -> None:
        if not 0 <= ensemble_weight <= 1:
            raise ValueError("ensemble_weight must be between 0 and 1")
        self.ensemble_weight = ensemble_weight
        self._forest = IsolationForest(
            n_estimators=200,
            contamination="auto",
            random_state=random_state,
            n_jobs=-1,
        )
        self._median: FloatArray | None = None
        self._scale: FloatArray | None = None
        self._robust_calibration: FloatArray | None = None
        self._isolation_calibration: FloatArray | None = None
        self._combined_calibration: FloatArray | None = None

    @staticmethod
    def _matrix(values: ArrayLike) -> FloatArray:
        matrix = np.asarray(values, dtype=np.float64)
        if matrix.ndim != 2 or matrix.shape[1] != len(FEATURE_NAMES):
            raise ValueError(f"expected matrix with {len(FEATURE_NAMES)} features")
        if not np.isfinite(matrix).all():
            raise ValueError("feature matrix contains NaN or Infinity")
        return matrix

    def _require_fitted(self) -> tuple[FloatArray, FloatArray]:
        if self._median is None or self._scale is None:
            raise RuntimeError("detector is not fitted")
        return self._median, self._scale

    def _components(self, values: ArrayLike) -> tuple[FloatArray, FloatArray, FloatArray]:
        matrix = self._matrix(values)
        median, scale = self._require_fitted()
        scaled = (matrix - median) / scale
        robust_z = np.abs(scaled)
        robust_raw = np.quantile(robust_z, 0.9, axis=1)
        isolation_raw = (
            np.zeros(len(matrix))
            if self.ensemble_weight == 1
            else -self._forest.score_samples(scaled)
        )
        return robust_raw, isolation_raw, robust_z

    _percentiles = staticmethod(percentiles)

    def fit(self, training: ArrayLike, calibration: ArrayLike) -> CalibratedAnomalyDetector:
        train = self._matrix(training)
        calibrate = self._matrix(calibration)
        if train.shape[0] < 20 or calibrate.shape[0] < 10:
            raise ValueError("at least 20 training and 10 calibration windows are required")

        self._median = np.median(train, axis=0)
        self._scale = robust_scale(train, self._median)
        if self.ensemble_weight != 1:
            self._forest.fit((train - self._median) / self._scale)

        robust_raw, isolation_raw, _ = self._components(calibrate)
        self._robust_calibration = np.sort(robust_raw)
        self._isolation_calibration = np.sort(isolation_raw)
        robust_pct = self._percentiles(robust_raw, self._robust_calibration)
        isolation_pct = self._percentiles(isolation_raw, self._isolation_calibration)
        combined = self.ensemble_weight * robust_pct + (1 - self.ensemble_weight) * isolation_pct
        self._combined_calibration = np.sort(combined)
        return self

    def _score_details(
        self, values: ArrayLike
    ) -> tuple[FloatArray, FloatArray, FloatArray, FloatArray]:
        if (
            self._robust_calibration is None
            or self._isolation_calibration is None
            or self._combined_calibration is None
        ):
            raise RuntimeError("detector is not fitted")
        robust_raw, isolation_raw, robust_z = self._components(values)
        robust_pct = self._percentiles(robust_raw, self._robust_calibration)
        isolation_pct = self._percentiles(isolation_raw, self._isolation_calibration)
        combined = self.ensemble_weight * robust_pct + (1 - self.ensemble_weight) * isolation_pct
        scores = self._percentiles(combined, self._combined_calibration)
        return scores, robust_pct, isolation_pct, robust_z

    def explain(self, values: ArrayLike, *, top_k: int = 3) -> list[ScoreExplanation]:
        scores, robust_pct, isolation_pct, robust_z = self._score_details(values)

        results: list[ScoreExplanation] = []
        limit = max(1, min(top_k, len(FEATURE_NAMES)))
        for index, score in enumerate(scores):
            strongest = np.argsort(robust_z[index])[::-1][:limit]
            results.append(
                ScoreExplanation(
                    anomaly_score=float(score),
                    strongest_features=tuple(FEATURE_NAMES[item] for item in strongest),
                    robust_percentile=float(robust_pct[index]),
                    isolation_percentile=(
                        float(isolation_pct[index]) if self.ensemble_weight != 1 else None
                    ),
                )
            )
        return results

    def score_samples(self, values: ArrayLike) -> FloatArray:
        scores, _, _, _ = self._score_details(values)
        return scores
