"""Persistence and hysteresis policy applied after per-window anomaly scoring."""

from __future__ import annotations

from collections import deque
from dataclasses import dataclass
from datetime import datetime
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
    repeated: bool = False


@dataclass(frozen=True, slots=True)
class PowerChange:
    timestamp: datetime
    delta_db: float
    peak_dbm: float


class _RepeatedBursts:
    """Pair opposite edges in overlapping 2 s windows and count separate excursions."""

    EDGE_DB = 2.0
    STRONG_EDGE_DB = 3.0
    LEVEL_SPAN_DB = 3.0
    MAX_WIDTH_S = 2.0
    MIN_SPACING_S = 3.0
    HORIZON_S = 20.0

    def __init__(self):
        self.rise: tuple[PowerChange, float] | None = None
        self.peaks: deque[tuple[datetime, float, bool]] = deque(maxlen=4)

    def update(self, change: PowerChange, score: float, threshold: float) -> bool:
        now = change.timestamp
        if change.delta_db >= self.EDGE_DB:
            self.rise = change, score
            return False
        if self.rise is None or change.delta_db > -self.EDGE_DB:
            return False
        rise, first_score = self.rise
        self.rise = None  # a second falling edge cannot reuse this rise
        if (
            (now - rise.timestamp).total_seconds() > self.MAX_WIDTH_S
            or abs(change.peak_dbm - rise.peak_dbm) > self.LEVEL_SPAN_DB
            or max(first_score, score) < threshold
            or (self.peaks and (now - self.peaks[-1][0]).total_seconds() < self.MIN_SPACING_S)
        ):
            return False
        strong = min(rise.delta_db, -change.delta_db) >= self.STRONG_EDGE_DB
        self.peaks.append((now, max(change.peak_dbm, rise.peak_dbm), strong))
        # A fourth observation is required if weaker edges contribute.
        if len(self.peaks) < 3:
            return False
        peaks = list(self.peaks)
        if all(strong for _, _, strong in peaks[-3:]):
            peaks = peaks[-3:]
        elif len(peaks) < 4:
            return False
        levels = [level for _, level, _ in peaks]
        return (now - peaks[0][0]).total_seconds() <= self.HORIZON_S and max(levels) - min(
            levels
        ) <= self.LEVEL_SPAN_DB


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
        confirm_pair: bool = False,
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
        self.confirm_pair = confirm_pair
        self.state = AlertState.NORMAL
        self._bursts = _RepeatedBursts()
        self._scores: deque[float] = deque(maxlen=self.ALERT_WINDOWS)
        self._low_streak = 0

    @staticmethod
    def _count(values: list[float], threshold: float, window: int) -> int:
        return sum(value >= threshold for value in values[-window:])

    def _candidate(self) -> AlertState:
        scores = list(self._scores)
        if self.confirm_pair:
            # C already requires frequency-local support in both halves of each
            # measured 2 s window. Two adjacent windows span 3 s at a 1 s stride.
            if len(scores) >= 2 and min(scores[-2:]) >= self.alert_threshold:
                return AlertState.ALERT
            if scores[-1] >= self.watch_threshold:
                return AlertState.WATCH
            if scores[-1] >= self.observe_threshold:
                return AlertState.OBSERVE
            return AlertState.NORMAL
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

    def update(self, score: float, change: PowerChange | None = None) -> Transition:
        if not 0 <= score <= 1:
            raise ValueError("score must be between 0 and 1")
        previous = self.state
        self._scores.append(score)
        repeated = change is not None and self._bursts.update(change, score, self.alert_threshold)
        candidate = AlertState.ALERT if repeated else self._candidate()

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
            repeated=repeated and score >= self.release_threshold,
        )
