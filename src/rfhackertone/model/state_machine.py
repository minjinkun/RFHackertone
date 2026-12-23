"""Persistence and hysteresis policy applied after per-window anomaly scoring."""

from __future__ import annotations

from collections import deque
from dataclasses import dataclass
from enum import IntEnum


class AlertState(IntEnum):
    NORMAL = 0
    OBSERVE = 1
    WATCH = 2
    ALERT = 3


@dataclass(frozen=True, slots=True)
class Transition:
    previous: AlertState
    current: AlertState
    changed: bool
    score: float


class AlertStateMachine:
    ALERT_WINDOWS = 12

    def __init__(
        self,
        *,
        observe_threshold: float = 0.95,
        watch_threshold: float = 0.98,
        alert_threshold: float = 0.995,
        release_threshold: float = 0.90,
        release_windows: int = 8,
    ) -> None:
        if not 0 <= release_threshold < observe_threshold < watch_threshold < alert_threshold <= 1:
            raise ValueError("thresholds must be strictly ordered")
        if release_windows < 1:
            raise ValueError("release_windows must be positive")
        self.observe_threshold = observe_threshold
        self.watch_threshold = watch_threshold
        self.alert_threshold = alert_threshold
        self.release_threshold = release_threshold
        self.release_windows = release_windows
        self.state = AlertState.NORMAL
        self._scores: deque[float] = deque(maxlen=self.ALERT_WINDOWS)
        self._low_streak = 0

    @staticmethod
    def _count(values: list[float], threshold: float, window: int) -> int:
        return sum(value >= threshold for value in values[-window:])

    def _candidate(self) -> AlertState:
        scores = list(self._scores)
        if (
            len(scores) >= self.ALERT_WINDOWS
            and self._count(scores, self.alert_threshold, self.ALERT_WINDOWS) >= 8
        ):
            return AlertState.ALERT
        if len(scores) >= 8 and self._count(scores, self.watch_threshold, 8) >= 5:
            return AlertState.WATCH
        if len(scores) >= 5 and self._count(scores, self.observe_threshold, 5) >= 3:
            return AlertState.OBSERVE
        return AlertState.NORMAL

    def update(self, score: float) -> Transition:
        if not 0 <= score <= 1:
            raise ValueError("score must be between 0 and 1")
        previous = self.state
        self._scores.append(score)
        candidate = self._candidate()

        if score < self.release_threshold:
            self._low_streak += 1
        else:
            self._low_streak = 0

        if candidate > self.state and score >= self.release_threshold:
            self.state = candidate
            self._low_streak = 0
        elif self.state > AlertState.NORMAL and self._low_streak >= self.release_windows:
            self.state = AlertState(self.state - 1)
            self._scores.clear()
            self._scores.append(score)
            self._low_streak = 0

        return Transition(
            previous=previous,
            current=self.state,
            changed=previous != self.state,
            score=score,
        )
