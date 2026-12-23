"""Sensor-and-band model registry with versioned artifact persistence."""

from __future__ import annotations

from collections import defaultdict
from collections.abc import Iterable
from dataclasses import dataclass
from datetime import UTC, datetime
from pathlib import Path
from typing import Any

import joblib
import numpy as np

from .dataset import FEATURE_NAMES, FeatureRecord, baseline_records
from .detector import CalibratedAnomalyDetector, ScoreExplanation

ARTIFACT_VERSION = "1.0"


@dataclass(frozen=True, slots=True)
class ChannelTrainingSummary:
    sensor_id: str
    band_name: str
    training_windows: int
    calibration_windows: int


class ChannelModelRegistry:
    """Keep independent baselines for each physical sensor and RF band."""

    def __init__(self, *, model_version: str = "rf-iforest-0.1.0") -> None:
        self.model_version = model_version
        self.trained_at: datetime | None = None
        self.detectors: dict[tuple[str, str], CalibratedAnomalyDetector] = {}
        self.training_summary: dict[tuple[str, str], ChannelTrainingSummary] = {}

    @property
    def channel_keys(self) -> tuple[tuple[str, str], ...]:
        return tuple(sorted(self.detectors))

    def fit(
        self,
        records: Iterable[FeatureRecord],
        *,
        calibration_fraction: float = 0.25,
        random_state: int = 42,
    ) -> ChannelModelRegistry:
        if not 0.2 <= calibration_fraction <= 0.5:
            raise ValueError("calibration_fraction must be between 0.2 and 0.5")

        grouped: dict[tuple[str, str], list[FeatureRecord]] = defaultdict(list)
        for record in baseline_records(records):
            grouped[record.channel_key].append(record)
        if not grouped:
            raise ValueError("no normal baseline records were provided")

        detectors: dict[tuple[str, str], CalibratedAnomalyDetector] = {}
        summaries: dict[tuple[str, str], ChannelTrainingSummary] = {}
        for channel_key, channel_records in sorted(grouped.items()):
            channel_records.sort(key=lambda record: record.timestamp)
            split_at = int(len(channel_records) * (1 - calibration_fraction))
            training_records = channel_records[:split_at]
            calibration_records = channel_records[split_at:]
            if len(training_records) < 20 or len(calibration_records) < 10:
                raise ValueError(
                    f"channel {channel_key} needs at least 20 training and 10 calibration windows"
                )

            training = np.asarray([record.features for record in training_records])
            calibration = np.asarray([record.features for record in calibration_records])
            detector = CalibratedAnomalyDetector(random_state=random_state)
            detector.fit(training, calibration)
            detectors[channel_key] = detector
            summaries[channel_key] = ChannelTrainingSummary(
                sensor_id=channel_key[0],
                band_name=channel_key[1],
                training_windows=len(training_records),
                calibration_windows=len(calibration_records),
            )

        self.detectors = detectors
        self.training_summary = summaries
        self.trained_at = datetime.now(UTC)
        return self

    def score(self, record: FeatureRecord) -> ScoreExplanation:
        try:
            detector = self.detectors[record.channel_key]
        except KeyError as exc:
            raise KeyError(f"no model for channel {record.channel_key}") from exc
        return detector.explain([record.features])[0]

    def save(self, path: str | Path) -> None:
        if not self.detectors or self.trained_at is None:
            raise RuntimeError("registry is not fitted")
        artifact: dict[str, Any] = {
            "artifact_version": ARTIFACT_VERSION,
            "model_version": self.model_version,
            "trained_at": self.trained_at.isoformat(),
            "feature_names": FEATURE_NAMES,
            "detectors": self.detectors,
            "training_summary": self.training_summary,
        }
        destination = Path(path)
        destination.parent.mkdir(parents=True, exist_ok=True)
        joblib.dump(artifact, destination)

    @classmethod
    def load(cls, path: str | Path) -> ChannelModelRegistry:
        artifact = joblib.load(Path(path))
        if not isinstance(artifact, dict) or artifact.get("artifact_version") != ARTIFACT_VERSION:
            raise ValueError("unsupported model artifact version")
        if tuple(artifact.get("feature_names", ())) != FEATURE_NAMES:
            raise ValueError("model artifact uses a different feature order")

        registry = cls(model_version=artifact["model_version"])
        registry.trained_at = datetime.fromisoformat(artifact["trained_at"])
        registry.detectors = artifact["detectors"]
        registry.training_summary = artifact["training_summary"]
        return registry
