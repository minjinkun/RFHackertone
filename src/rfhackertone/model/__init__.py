"""Anomaly scoring and alert state owned by role A."""

from .detector import CalibratedAnomalyDetector
from .evaluation import ComparisonReport, compare_candidates
from .fusion import FusedDetection, SensorDetection, fuse_detections
from .registry import ChannelModelRegistry
from .state_machine import AlertState, AlertStateMachine, Transition

__all__ = [
    "AlertState",
    "AlertStateMachine",
    "CalibratedAnomalyDetector",
    "ChannelModelRegistry",
    "ComparisonReport",
    "FusedDetection",
    "SensorDetection",
    "Transition",
    "compare_candidates",
    "fuse_detections",
]
