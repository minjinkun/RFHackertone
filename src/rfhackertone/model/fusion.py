"""Fuse temporally aligned detections from independent RF sensors."""

from __future__ import annotations

from collections.abc import Iterable
from dataclasses import dataclass
from datetime import datetime
from enum import StrEnum

from .state_machine import AlertState


class FusionConfidence(StrEnum):
    LOW = "LOW"
    MEDIUM = "MEDIUM"
    HIGH = "HIGH"


class SourceScope(StrEnum):
    UNKNOWN = "UNKNOWN"
    INTERNAL_LIKELY = "INTERNAL_LIKELY"


@dataclass(frozen=True, slots=True)
class SensorDetection:
    timestamp: datetime
    session_id: str
    sensor_id: str
    band_name: str
    score: float
    state: AlertState


@dataclass(frozen=True, slots=True)
class FusedDetection:
    timestamp: datetime
    session_id: str
    band_name: str
    sensor_ids: tuple[str, ...]
    max_score: float
    state: AlertState
    confidence: FusionConfidence
    source_scope: SourceScope


def fuse_latest(
    cluster: list[SensorDetection], *, require_multiple: bool = False, watch_threshold: float = 0.0
) -> FusedDetection:
    strongest_by_sensor: dict[str, SensorDetection] = {}
    for item in cluster:
        previous = strongest_by_sensor.get(item.sensor_id)
        if previous is None or (item.state, item.score) > (previous.state, previous.score):
            strongest_by_sensor[item.sensor_id] = item
    detections = list(strongest_by_sensor.values())
    supporting = [
        item
        for item in detections
        if item.state >= AlertState.WATCH and item.score >= watch_threshold
    ]
    base_state = max(item.state for item in detections)

    if len(supporting) >= 2:
        state = AlertState.ALERT
        confidence = FusionConfidence.HIGH
        # External sources may also reach several receivers.
        source_scope = SourceScope.UNKNOWN
    elif len(detections) >= 2:
        state = base_state
        confidence = FusionConfidence.MEDIUM
        source_scope = SourceScope.UNKNOWN
    else:
        state = base_state
        confidence = FusionConfidence.LOW
        source_scope = SourceScope.UNKNOWN

    if require_multiple and len(supporting) < 2:
        state = min(state, AlertState.WATCH)
    contributors = (
        supporting
        if len(supporting) >= 2
        else [d for d in detections if d.state >= AlertState.WATCH] or detections
    )
    return FusedDetection(
        timestamp=max(item.timestamp for item in cluster),
        session_id=detections[0].session_id,
        band_name=detections[0].band_name,
        sensor_ids=tuple(sorted(d.sensor_id for d in contributors)),
        max_score=max(item.score for item in contributors),
        state=state,
        confidence=confidence,
        source_scope=source_scope,
    )


def fuse_detections(
    detections: Iterable[SensorDetection],
    *,
    tolerance_seconds: float = 2.0,
) -> list[FusedDetection]:
    if tolerance_seconds < 0:
        raise ValueError("tolerance_seconds must be non-negative")
    ordered = sorted(
        detections,
        key=lambda item: (item.session_id, item.band_name, item.timestamp),
    )
    if not ordered:
        return []
    for detection in ordered:
        if not 0 <= detection.score <= 1:
            raise ValueError("scores must be between 0 and 1")

    results: list[FusedDetection] = []
    cluster: list[SensorDetection] = [ordered[0]]
    anchor = ordered[0]
    for detection in ordered[1:]:
        delta = (detection.timestamp - anchor.timestamp).total_seconds()
        if (
            detection.session_id == anchor.session_id
            and detection.band_name == anchor.band_name
            and delta <= tolerance_seconds
        ):
            cluster.append(detection)
            continue
        results.append(fuse_latest(cluster))
        cluster = [detection]
        anchor = detection
    results.append(fuse_latest(cluster))
    return results
