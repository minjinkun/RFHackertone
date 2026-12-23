"""Sensor-and-band model registry with versioned artifact persistence."""

from __future__ import annotations

from collections import defaultdict, deque
from collections.abc import Iterable
from dataclasses import dataclass, replace
from datetime import UTC, datetime, timedelta
from pathlib import Path
from typing import Any

import joblib
import numpy as np

from .candidates import CandidateDetector, build_candidate
from .dataset import FEATURE_NAMES, FeatureRecord, baseline_records
from .detector import ScoreExplanation
from .pipeline import ScoredWindow
from .state_machine import PowerChange
from .thresholds import policy_from_alert_threshold

ARTIFACT_VERSION = "2.0"
BASELINES = {"pooled": None, "empty": "BASELINE_EMPTY", "pre_exam": "BASELINE_PRE_EXAM"}
_FEATURE_INDEX = {name: i for i, name in enumerate(FEATURE_NAMES)}
_DELTA_IDX = _FEATURE_INDEX["rssi_delta_db"]
_MAX_RSSI_IDX = _FEATURE_INDEX["max_rssi_dbm"]


@dataclass(frozen=True, slots=True)
class ChannelTrainingSummary:
    sensor_id: str
    band_name: str
    training_windows: int
    calibration_windows: int


class ChannelModelRegistry:
    """Keep independent baselines for each physical sensor and RF band."""

    def __init__(
        self,
        *,
        model_version: str = "rf-0.2.0",
        candidate: str = "ensemble",
        baseline: str = "pooled",
    ) -> None:
        self.model_version = model_version
        self.candidate = candidate
        self.detect_repeats = candidate == "lstm"
        self.baseline = baseline
        self.policy = policy_from_alert_threshold(0.995)
        self.channel_specs = {}
        self.medians = {}
        self.baseline_end = {}
        self.selection_end = None
        self.trained_at: datetime | None = None
        self.detectors: dict[tuple[str, str], CandidateDetector] = {}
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
        stride_seconds: float = 1.0,
    ) -> ChannelModelRegistry:
        if not 0.2 <= calibration_fraction <= 0.5:
            raise ValueError("calibration_fraction must be between 0.2 and 0.5")

        grouped: dict[tuple[str, str], list[FeatureRecord]] = defaultdict(list)
        for record in baseline_records(records):
            if BASELINES[self.baseline] in (None, record.phase):
                grouped[record.channel_key].append(record)
        if not grouped:
            raise ValueError("no normal baseline records were provided")

        split_indices = {
            key: int(len(rows) * (1 - calibration_fraction)) for key, rows in grouped.items()
        }
        return self._fit_channels(
            grouped, split_indices, random_state=random_state, stride_seconds=stride_seconds
        )

    def _fit_channels(
        self,
        grouped: dict[tuple[str, str], list[FeatureRecord]],
        split_indices: dict[tuple[str, str], int],
        *,
        random_state: int,
        stride_seconds: float = 1.0,
    ) -> ChannelModelRegistry:
        """Fit preselected channels at explicit chronological calibration boundaries."""
        paired = self.candidate == "persistence"
        policy = replace(
            policy_from_alert_threshold(0.995, confirm_pair=paired), stride_seconds=stride_seconds
        )
        detectors: dict[tuple[str, str], CandidateDetector] = {}
        summaries: dict[tuple[str, str], ChannelTrainingSummary] = {}
        specs = {}
        medians = {}
        ends = {}
        for channel_key, channel_records in sorted(grouped.items()):
            channel_records.sort(key=lambda record: record.timestamp)
            split_at = split_indices[channel_key]
            specs[channel_key] = (channel_records[0].band_limits, channel_records[0].window_seconds)
            if paired and (
                stride_seconds != 1
                or specs[channel_key][1] != 2
                or not channel_key[0].endswith("-adaptive-v2")
            ):
                raise ValueError(
                    "persistence requires adaptive-v2 features, 2 s windows and 1 s stride"
                )
            if any(
                (r.band_limits, r.window_seconds) != specs[channel_key] for r in channel_records
            ):
                raise ValueError(f"inconsistent band or window for {channel_key}")
            ends[channel_key] = channel_records[-1].timestamp + timedelta(
                seconds=channel_records[-1].window_seconds
            )
            # Purge overlapping RF windows at the train/calibration boundary.
            boundary = channel_records[split_at].timestamp
            training_records = [
                r
                for r in channel_records[:split_at]
                if r.timestamp + timedelta(seconds=r.window_seconds) <= boundary
            ]
            calibration_records = channel_records[split_at:]
            if len(training_records) < 20 or len(calibration_records) < 10:
                raise ValueError(
                    f"channel {channel_key} needs at least 20 training and 10 calibration windows"
                )

            training = np.asarray([record.features for record in training_records])
            medians[channel_key] = np.median(training, axis=0)
            calibration = np.asarray([record.features for record in calibration_records])
            detector = build_candidate(self.candidate, random_state=random_state)
            if self.candidate == "lstm":
                from .lstm import sequences

                training = sequences(training_records, stride=stride_seconds)
                calibration = sequences(calibration_records, stride=stride_seconds)
            detector.fit(training, calibration)
            detectors[channel_key] = detector
            summaries[channel_key] = ChannelTrainingSummary(
                sensor_id=channel_key[0],
                band_name=channel_key[1],
                training_windows=len(training_records),
                calibration_windows=len(calibration_records),
            )

        self.channel_specs = specs
        self.medians = medians
        self.selection_end = None
        self.policy = policy
        self.baseline_end = ends
        self.detectors = detectors
        self.training_summary = summaries
        self.trained_at = datetime.now(UTC)
        return self

    def score_batch(
        self,
        records: Iterable[FeatureRecord],
        *,
        history: dict[tuple[str, str, str], deque[FeatureRecord]] | None = None,
    ) -> list[tuple[ScoredWindow, ScoreExplanation]]:
        grouped = defaultdict(list)
        for record in records:
            key = record.channel_key
            if key not in self.detectors:
                raise ValueError(f"channel without baseline: {key}")
            if (record.band_limits, record.window_seconds) != self.channel_specs[key]:
                raise ValueError(f"band or window differs from baseline for {key}")
            grouped[key].append(record)
        result = []
        for key, rows in grouped.items():
            if self.candidate == "lstm":
                from .lstm import sequences

                rows.sort(key=lambda r: r.timestamp)
                values = sequences(rows, history, stride=self.policy.stride_seconds)
            else:
                values = [r.features for r in rows]
            explanations = self.detectors[key].explain(values)
            for r, explanation in zip(rows, explanations, strict=True):
                name = explanation.strongest_features[0]
                index = _FEATURE_INDEX[name]
                change = None
                if (
                    self.detect_repeats
                    and r.window_seconds == 2
                    and self.policy.stride_seconds == 1
                ):
                    change = PowerChange(
                        r.timestamp,
                        float(r.features[_DELTA_IDX]),
                        float(r.features[_MAX_RSSI_IDX]),
                    )
                window = ScoredWindow(
                    r.timestamp,
                    r.session_id,
                    *key,
                    explanation.anomaly_score,
                    r.sample_id,
                    (name, float(r.features[index]), float(self.medians[key][index])),
                    change,
                )
                result.append((window, explanation))
        return result

    def score(self, record: FeatureRecord) -> ScoreExplanation:
        return self.score_batch([record])[0][1]

    def save(self, path: str | Path) -> None:
        if not self.detectors or self.trained_at is None:
            raise RuntimeError("registry is not fitted")
        artifact: dict[str, Any] = {
            "artifact_version": ARTIFACT_VERSION,
            "candidate": self.candidate,
            "detect_repeats": self.detect_repeats,
            "baseline": self.baseline,
            "policy": self.policy,
            "channel_specs": self.channel_specs,
            "medians": self.medians,
            "baseline_end": self.baseline_end,
            "selection_end": self.selection_end,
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
        try:
            artifact = joblib.load(Path(path))
        except ModuleNotFoundError as exc:
            if exc.name != "torch":
                raise
            raise ValueError("LSTM requires PyTorch. Install rfhackertone[lstm].") from exc
        if not isinstance(artifact, dict) or artifact.get("artifact_version") != ARTIFACT_VERSION:
            raise ValueError("unsupported model artifact version")
        if tuple(artifact.get("feature_names", ())) != FEATURE_NAMES:
            raise ValueError("model artifact uses a different feature order")

        registry = cls(
            model_version=artifact["model_version"],
            candidate=artifact["candidate"],
            baseline=artifact["baseline"],
        )
        # Preserve decisions of previously distributed, sustained-only models.
        registry.detect_repeats = artifact.get("detect_repeats", False)
        registry.policy = artifact["policy"]
        # Slotted policies stored before the pair rule have one fewer pickle field.
        if not hasattr(registry.policy, "confirm_pair"):
            registry.policy = replace(registry.policy, confirm_pair=False)
        registry.channel_specs = artifact["channel_specs"]
        registry.medians = artifact["medians"]
        registry.baseline_end = artifact["baseline_end"]
        registry.selection_end = artifact["selection_end"]
        registry.trained_at = datetime.fromisoformat(artifact["trained_at"])
        registry.detectors = artifact["detectors"]
        registry.training_summary = artifact["training_summary"]
        return registry
