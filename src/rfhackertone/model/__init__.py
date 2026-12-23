"""Anomaly scoring and alert state owned by role A."""

from .detector import CalibratedAnomalyDetector
from .evaluation import ComparisonReport, assess, compare_candidates
from .events import DashboardEvents
from .fusion import FusedDetection, SensorDetection, fuse_detections
from .pipeline import EventPipeline, frames
from .registry import ChannelModelRegistry
from .state_machine import AlertState, AlertStateMachine, Transition

__all__ = [
    "AlertState",
    "AlertStateMachine",
    "CalibratedAnomalyDetector",
    "ChannelModelRegistry",
    "ComparisonReport",
    "DashboardEvents",
    "EventPipeline",
    "FusedDetection",
    "SensorDetection",
    "Transition",
    "assess",
    "compare_candidates",
    "frames",
    "fuse_detections",
]
