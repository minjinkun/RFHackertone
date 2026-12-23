from __future__ import annotations

from datetime import UTC, datetime, timedelta

import numpy as np

from rfhackertone.model.dataset import FeatureRecord
from rfhackertone.model.evaluation import compare_candidates


def _make_records() -> list[FeatureRecord]:
    rng = np.random.default_rng(31)
    center = np.array([-82, -61, -93, 0.05, 0.04, 0.70, 1, 45, 1.0])
    scale = np.array([1.5, 2.0, 0.8, 0.01, 0.01, 0.03, 0.3, 8, 0.4])
    start = datetime(2026, 12, 23, tzinfo=UTC)
    records: list[FeatureRecord] = []

    def append_phase(count: int, phase: str, truth: str, offset: int) -> None:
        values = rng.normal(center, scale, size=(count, center.size))
        if truth == "ANOMALY":
            values[:, 3] += 0.30
            values[:, 4] += 0.25
            values[:, 6] += 8
            values[:, 7] += 150
        values[:, 3:6] = np.clip(values[:, 3:6], 0, 1)
        values[:, 6] = np.maximum(0, np.round(values[:, 6]))
        values[:, 7] = np.maximum(0, values[:, 7])
        session = phase.lower()
        for index, row in enumerate(values):
            records.append(
                FeatureRecord(
                    sample_id=f"{phase}-{index:04d}",
                    timestamp=start + timedelta(seconds=offset + index),
                    sensor_id="sensor-01",
                    band_name="wifi-2g",
                    features=tuple(row),
                    session_id=session,
                    phase=phase,
                    scenario="controlled" if truth == "ANOMALY" else None,
                    ground_truth=truth,
                )
            )

    append_phase(120, "BASELINE_EMPTY", "NORMAL", 0)
    append_phase(120, "VALIDATION_NORMAL", "NORMAL", 1000)
    append_phase(40, "INJECTED_ANOMALY", "ANOMALY", 2000)
    return records


def test_candidate_comparison_recommends_measured_model() -> None:
    report = compare_candidates(
        _make_records(),
        candidate_names=(
            "robust",
            "isolation_forest",
            "ensemble",
            "one_class_svm",
            "lof",
        ),
        target_false_alerts_per_hour=1.0,
    )

    assert report.recommended_candidate in {
        "robust",
        "isolation_forest",
        "ensemble",
        "one_class_svm",
        "lof",
    }
    assert len(report.candidates) == 5
    assert all(candidate.roc_auc is not None for candidate in report.candidates)
    assert all((candidate.roc_auc or 0) > 0.9 for candidate in report.candidates)
