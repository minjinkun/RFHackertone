"""Deliver one A session to B's existing internal API in observation order."""

from __future__ import annotations

import math
import sys
import time
from collections import Counter
from collections.abc import Iterable, Iterator
from itertools import groupby
from operator import attrgetter

import httpx

from .dataset import FeatureRecord
from .events import DashboardEvents
from .pipeline import EventPipeline, Frame
from .registry import ChannelModelRegistry

SNAPSHOT = "/api/v1/dashboard/snapshot"
SESSION = "/internal/v1/session"
PREDICTIONS = "/internal/v1/predictions"
MESSAGES = "/internal/v1/messages"


def live_frames(registry: ChannelModelRegistry, rows: Iterable[FeatureRecord]) -> Iterator[Frame]:
    """Keep the detectors and hysteresis alive across successive input timestamps."""
    engine = EventPipeline(registry.policy)
    history = {}
    for _, records in groupby(rows, attrgetter("timestamp")):
        batch = list(records)
        if len({r.session_id for r in batch}) != 1:
            raise ValueError("send requires one session")
        windows = sorted(
            (w for w, _ in registry.score_batch(batch, history=history)),
            key=attrgetter("band_name", "sensor_id"),
        )
        for _, channel in groupby(windows, attrgetter("band_name")):
            yield engine.update(list(channel))


def _request(client: httpx.Client, method: str, path: str, body=None) -> httpx.Response:
    # B deduplicates predictions by channel/time and events by message_id.
    for attempt in range(4):
        try:
            response = client.request(method, path, json=body)
        except httpx.TransportError as exc:
            if attempt == 3:
                raise ValueError(f"{path}: {exc}") from exc
        else:
            if response.is_success:
                return response
            if response.status_code not in (408, 429, 500, 502, 503, 504) or attempt == 3:
                raise ValueError(f"{path}: HTTP {response.status_code} {response.text[:600]}")
        time.sleep(0.25 * 2**attempt)
    raise AssertionError("unreachable")


def _session(client: httpx.Client, first: Frame, mode: str) -> dict:
    response = _request(client, "GET", SNAPSHOT)
    source = response.headers.get("X-RF-Event-Source")
    if source is None:
        print("B did not advertise event source. Check RF_EVENT_SOURCE=model.", file=sys.stderr)
    elif source != "model":
        raise ValueError("B requires RF_EVENT_SOURCE=model for fused events")
    current = response.json()["session"]
    if current and current["session_id"] == first.session_id:
        if current["status"] == "FINISHED" or current["mode"] != mode:
            raise ValueError("session already finished or mode does not match")
        if current["status"] == "RUNNING":
            return current
    elif current and current["status"] != "FINISHED":
        raise ValueError("another session is active on B")
    else:
        current = {"session_id": first.session_id, "display_name": first.session_id, "mode": mode}
    session = dict(
        current,
        status="RUNNING",
        started_at=current.get("started_at") or first.timestamp.isoformat(),
    )
    _request(client, "PUT", SESSION, {"session": session})
    return session


def send_frames(
    client: httpx.Client,
    stream: Iterable[Frame],
    model_version: str,
    *,
    mode: str,
    interval: float = 0,
    end_session: bool = False,
) -> dict:
    if not math.isfinite(interval) or interval < 0:
        raise ValueError("interval must be finite and non-negative")
    adapter = DashboardEvents(model_version)
    totals = Counter()
    session = None
    previous = None

    def event(message):
        result = _request(client, "POST", MESSAGES, message).json()["result"]
        totals[message["type"]] += 1
        totals[result] += 1

    for frame in stream:
        if session is None:
            session = _session(client, frame, mode)
        if session["session_id"] != frame.session_id:
            raise ValueError("send requires one session")
        if interval and previous is not None and previous != frame.timestamp:
            time.sleep(interval)
        previous = frame.timestamp
        # Keep gap closures before fresh scores. B publishes score_update from predictions.
        for kind, group in groupby(adapter.apply(frame), lambda m: m["type"]):
            if kind == "score_update":
                batch = [dict(m["payload"], model_version=model_version) for m in group]
                counts = _request(client, "POST", PREDICTIONS, batch).json()
                totals["scores"] += len(batch)
                totals.update(counts)
            else:
                for message in group:
                    event(message)
    if session is None:
        raise ValueError("empty session")
    if end_session:
        current = _request(client, "GET", SNAPSHOT).json()["session"]
        if not current or current["session_id"] != session["session_id"]:
            raise ValueError("B switched sessions before close")
        for message in adapter.finish(session["session_id"]):
            event(message)
        session = dict(current, status="FINISHED")
        _request(client, "PUT", SESSION, {"session": session})
    return {"session_id": session["session_id"], "status": session["status"], **totals}
