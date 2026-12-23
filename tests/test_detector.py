from __future__ import annotations

import numpy as np

from rfhackertone.model.detector import CalibratedAnomalyDetector


def test_controlled_anomalies_score_above_normal_windows() -> None:
    rng = np.random.default_rng(42)
    center = np.array([-82, -61, -93, 0.05, 0.04, 0.70, 1, 45, 1.0])
    scale = np.array([1.5, 2.0, 0.8, 0.01, 0.01, 0.03, 0.3, 8, 0.4])
    training = rng.normal(center, scale, size=(240, center.size))
    calibration = rng.normal(center, scale, size=(80, center.size))
    normal = rng.normal(center, scale, size=(40, center.size))
    anomaly = rng.normal(center, scale, size=(40, center.size))
    anomaly[:, 3] += 0.30
    anomaly[:, 4] += 0.25
    anomaly[:, 6] += 8
    anomaly[:, 7] += 150

    detector = CalibratedAnomalyDetector(random_state=42).fit(training, calibration)
    normal_scores = detector.score_samples(normal)
    anomaly_scores = detector.score_samples(anomaly)

    assert np.median(anomaly_scores) > np.median(normal_scores)
    assert np.quantile(anomaly_scores, 0.25) >= 0.95
    explanation = detector.explain(anomaly[:1])[0]
    assert "occupancy_ratio" in explanation.strongest_features
