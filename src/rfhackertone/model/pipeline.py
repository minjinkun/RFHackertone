"""One temporal decision path for threshold search, evaluation and dashboard replay."""

from __future__ import annotations

import math
from collections import defaultdict
from collections.abc import Iterable, Iterator
from dataclasses import dataclass
from datetime import datetime
from itertools import groupby

from .fusion import FusedDetection, SensorDetection, fuse_latest
from .state_machine import AlertState, AlertStateMachine, PowerChange, Transition


@dataclass(frozen=True, slots=True)
class ScoredWindow:
    timestamp: datetime
    session_id: str
    sensor_id: str
    band_name: str
    score: float
    sample_id: str = ""
    feature_comparison: tuple[str, float, float] | None = None
    power_change: PowerChange | None = None

    @property
    def channel_key(self) -> tuple[str, str, str]:
        return self.session_id, self.sensor_id, self.band_name


@dataclass(frozen=True, slots=True)
class ThresholdPolicy:
    observe: float
    watch: float
    alert: float
    release: float
    release_windows: int = 8
    require_multiple: bool = False
    tolerance_seconds: float = 2.0
    stride_seconds: float = 1.0
    confirm_pair: bool = False

    def __post_init__(self):
        if not math.isfinite(self.stride_seconds) or self.stride_seconds <= 0:
            raise ValueError("stride_seconds must be positive and finite")
        if not math.isfinite(self.tolerance_seconds) or self.tolerance_seconds < 0:
            raise ValueError("invalid fusion tolerance")
        self.build_state_machine()

    def build_state_machine(self) -> AlertStateMachine:
        return AlertStateMachine(
            observe_threshold=self.observe,
            watch_threshold=self.watch,
            alert_threshold=self.alert,
            release_threshold=self.release,
            release_windows=self.release_windows,
            confirm_pair=self.confirm_pair,
        )


@dataclass(frozen=True, slots=True)
class Frame:
    session_id: str
    band_name: str
    timestamp: datetime
    updates: list[tuple[ScoredWindow, Transition]]
    fused: FusedDetection
    interrupted: bool
    first_alert: bool


class EventPipeline:
    """Submit one timestamp per session and band, with all its sensor observations."""

    def __init__(self, policy: ThresholdPolicy):
        self.policy = policy
        self._machines: dict[tuple[str, str, str], AlertStateMachine] = {}
        self._latest: dict[tuple[str, str], dict[str, SensorDetection]] = defaultdict(dict)
        self._last_time: dict[tuple[str, str], datetime] = {}
        self._alerted: set[tuple[str, str]] = set()

    def update(self, batch: list[ScoredWindow]) -> Frame:
        if not batch:
            raise ValueError("empty observation batch")
        first = batch[0]
        key = (first.session_id, first.band_name)
        now = first.timestamp
        previous = self._last_time.get(key)
        if previous is not None and previous >= now:
            raise ValueError("timestamps must strictly increase per session and band")
        if len({w.sensor_id for w in batch}) != len(batch):
            raise ValueError("duplicate sensor timestamp")
        if any(
            (w.session_id, w.band_name, w.timestamp) != (*key, now) or not 0 <= w.score <= 1
            for w in batch
        ):
            raise ValueError("invalid score or mixed observation batch")
        self._last_time[key] = now
        gap = 1.5 * self.policy.stride_seconds
        interrupted = previous is not None and (now - previous).total_seconds() > gap
        latest = self._latest[key]
        if interrupted:
            latest.clear()
            self._alerted.discard(key)

        updates = []
        for w in batch:
            old = latest.get(w.sensor_id)
            if old is None or (now - old.timestamp).total_seconds() > gap:
                self._machines[w.channel_key] = self.policy.build_state_machine()
            transition = self._machines[w.channel_key].update(w.score, w.power_change)
            if self.policy.require_multiple:
                before = min(transition.previous, AlertState.WATCH)
                after = min(transition.current, AlertState.WATCH)
                transition = Transition(
                    before, after, before != after, w.score, transition.repeated
                )
            updates.append((w, transition))
            latest[w.sensor_id] = SensorDetection(
                now, w.session_id, w.sensor_id, w.band_name, w.score, transition.current
            )

        fresh = [
            d
            for d in latest.values()
            if (now - d.timestamp).total_seconds() <= self.policy.tolerance_seconds
        ]
        fused = fuse_latest(
            fresh, require_multiple=self.policy.require_multiple, watch_threshold=self.policy.watch
        )
        first_alert = fused.state == AlertState.ALERT and key not in self._alerted
        if first_alert:
            self._alerted.add(key)
        elif fused.state < AlertState.WATCH:
            self._alerted.discard(key)
        return Frame(*key, now, updates, fused, interrupted, first_alert)


def frames(windows: Iterable[ScoredWindow], policy: ThresholdPolicy) -> Iterator[Frame]:
    engine = EventPipeline(policy)

    def key(w: ScoredWindow):
        return w.timestamp, w.session_id, w.band_name

    for _, batch in groupby(sorted(windows, key=lambda w: (*key(w), w.sensor_id)), key=key):
        yield engine.update(list(batch))
