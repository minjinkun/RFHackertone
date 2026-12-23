from __future__ import annotations

import json
from datetime import UTC, datetime, timedelta

import httpx
import pytest

from rfhackertone.model.delivery import MESSAGES, PREDICTIONS, SESSION, SNAPSHOT, send_frames
from rfhackertone.model.pipeline import ScoredWindow, frames
from rfhackertone.model.thresholds import policy_from_alert_threshold


def stream():
    start = datetime(2026, 1, 1, tzinfo=UTC)
    rows = [
        ScoredWindow(start + timedelta(seconds=i), "exam", sensor, "wifi", 1.0)
        for i in range(10)
        for sensor in ("a", "b")
    ]
    return frames(rows, policy_from_alert_threshold(0.995))


def snapshot(session=None, source="model"):
    return httpx.Response(200, json={"session": session}, headers={"X-RF-Event-Source": source})


@pytest.mark.parametrize(
    "session,source,error",
    [
        (None, "derive", "RF_EVENT_SOURCE=model"),
        ({"session_id": "different", "status": "RUNNING"}, "model", "another session"),
        ({"session_id": "exam", "status": "FINISHED"}, "model", "finished"),
        ({"session_id": "exam", "status": "RUNNING", "mode": "LIVE"}, "model", "mode"),
    ],
)
def test_reject_incompatible_backend_before_writing(session, source, error):
    def handle(request):
        assert request.method == "GET" and request.url.path == SNAPSHOT
        return snapshot(session, source)

    with (
        httpx.Client(base_url="http://local", transport=httpx.MockTransport(handle)) as client,
        pytest.raises(ValueError, match=error),
    ):
        send_frames(client, stream(), "m1", mode="REPLAY")


def test_retry_same_message_and_finish_in_order(monkeypatch):
    waits = []
    monkeypatch.setattr("rfhackertone.model.delivery.time.sleep", waits.append)
    session = None
    scores, events, writes = [], [], []

    def handle(request):
        nonlocal session
        path = request.url.path
        if path == SNAPSHOT:
            return snapshot(session)
        body = json.loads(request.content)
        if path == SESSION:
            session = body["session"]
            writes.append(session["status"])
            return httpx.Response(200, json={"result": "applied"})
        if path == PREDICTIONS:
            assert len(body) == 2 and all(p["model_version"] == "m1" for p in body)
            scores.append(body)
            if len(scores) == 1:
                raise httpx.ConnectError("unavailable")
            return httpx.Response(200, json={"applied": len(body), "late": 0, "duplicate": 0})
        assert path == MESSAGES
        events.append(body)
        writes.append(body["type"])
        if len(events) == 1:
            return httpx.Response(503)
        return httpx.Response(200, json={"result": "duplicate" if len(events) == 2 else "applied"})

    with httpx.Client(base_url="http://local", transport=httpx.MockTransport(handle)) as client:
        result = send_frames(client, stream(), "m1", mode="REPLAY", end_session=True)
    assert scores[0] == scores[1]
    assert events[0] == events[1]
    assert events[0]["payload"]["state"] == "ALERT"
    assert len({m["payload"]["event_id"] for m in events}) == 1
    assert writes[0] == "RUNNING" and writes[-2:] == ["event_closed", "FINISHED"]
    assert result["scores"] == 20 and result["duplicate"] == 1 and result["event_upsert"] == 3
    assert waits == [0.25, 0.25]


def test_backend_conflict_is_not_retried_or_treated_as_session_end():
    writes = []

    def handle(request):
        if request.url.path == SNAPSHOT:
            return snapshot({"session_id": "exam", "status": "RUNNING", "mode": "REPLAY"})
        writes.append(request.url.path)
        if request.url.path == PREDICTIONS:
            return httpx.Response(200, json={"applied": 2})
        return httpx.Response(
            409, json={"error": {"code": "EVENT_SOURCE_MISMATCH", "request_id": "req-42"}}
        )

    with (
        httpx.Client(base_url="http://local", transport=httpx.MockTransport(handle)) as client,
        pytest.raises(ValueError, match="409.*EVENT_SOURCE_MISMATCH.*req-42"),
    ):
        send_frames(client, stream(), "m1", mode="REPLAY", end_session=True)
    assert writes == [PREDICTIONS] * 8 + [MESSAGES]
