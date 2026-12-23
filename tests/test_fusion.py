from __future__ import annotations

from datetime import UTC, datetime, timedelta

from rfhackertone.model.fusion import (
    FusionConfidence,
    SensorDetection,
    SourceScope,
    fuse_detections,
)
from rfhackertone.model.state_machine import AlertState


def test_two_watch_sensors_create_corroborated_alert() -> None:
    timestamp = datetime(2026, 12, 23, tzinfo=UTC)
    detections = [
        SensorDetection(timestamp, "exam-01", "sensor-01", "wifi-2g", 0.99, AlertState.WATCH),
        SensorDetection(
            timestamp + timedelta(seconds=1),
            "exam-01",
            "sensor-02",
            "wifi-2g",
            0.98,
            AlertState.WATCH,
        ),
    ]

    fused = fuse_detections(detections)

    assert len(fused) == 1
    assert fused[0].state is AlertState.ALERT
    assert fused[0].confidence is FusionConfidence.HIGH
    assert fused[0].source_scope is SourceScope.INTERNAL_LIKELY
    assert fused[0].sensor_ids == ("sensor-01", "sensor-02")


def test_single_sensor_remains_low_confidence() -> None:
    detection = SensorDetection(
        datetime(2026, 12, 23, tzinfo=UTC),
        "exam-01",
        "sensor-01",
        "wifi-2g",
        1.0,
        AlertState.ALERT,
    )

    fused = fuse_detections([detection])

    assert fused[0].state is AlertState.ALERT
    assert fused[0].confidence is FusionConfidence.LOW
    assert fused[0].source_scope is SourceScope.UNKNOWN


def test_different_sessions_are_not_fused() -> None:
    timestamp = datetime(2026, 12, 23, tzinfo=UTC)
    detections = [
        SensorDetection(timestamp, "exam-01", "sensor-01", "wifi-2g", 0.99, AlertState.WATCH),
        SensorDetection(timestamp, "exam-02", "sensor-02", "wifi-2g", 0.99, AlertState.WATCH),
    ]

    assert len(fuse_detections(detections)) == 2
