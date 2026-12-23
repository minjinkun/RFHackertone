from __future__ import annotations

import json
import socket
import threading
import time
from contextlib import contextmanager

import httpx
import pytest
from conftest import SESSION

from rf_backend.app import Server, create_app
from rf_backend.config import Settings
from rf_backend.contract import REVIEW_RESPONSE, SNAPSHOT, check, check_message, iso, load_json

SNAPSHOT_URL = "/api/v1/dashboard/snapshot"
STREAM_URL = "/api/v1/dashboard/stream"


@contextmanager
def serve(settings: Settings):
    """실제 HTTP 서버로 검사한다. 테스트용 클라이언트는 끝나지 않는 SSE를 읽지 못한다."""
    with socket.socket() as probe:
        probe.bind(("127.0.0.1", 0))
        port = probe.getsockname()[1]
    server = Server(create_app(settings), port=port, log_level="error")
    thread = threading.Thread(target=server.run, daemon=True)
    thread.start()
    while not server.started:
        assert thread.is_alive()
        time.sleep(0.01)
    try:
        with httpx.Client(base_url=f"http://127.0.0.1:{port}", timeout=5) as client:
            client.server = server
            yield client
    finally:
        server.should_exit = True
        thread.join(5)


@pytest.fixture
def client(tmp_path):
    with serve(Settings(db_path=str(tmp_path / "rf.sqlite3"), heartbeat_s=0.2)) as c:
        yield c


def events(response: httpx.Response):
    """SSE 블록을 (id, message)로 바꾸고 계약을 검사한다."""
    fields: dict[str, str] = {}
    for line in response.iter_lines():
        if line:
            name, value = line.split(": ", 1)
            fields[name] = value
            continue
        message = check_message(json.loads(fields["data"]))
        assert fields["event"] == message["type"]
        assert fields.get("id") in (None, message["message_id"])
        yield fields.get("id"), message
        fields = {}


def predict(client, state="NORMAL", offset=0.0, **extra):
    response = client.post("/internal/v1/predictions", json={
        "timestamp": iso(time.time() + offset), "sensor_id": "sensor-01",
        "band_name": "wifi-2g", "anomaly_score": 0.5, "state": state, **extra})
    assert response.status_code == 200, response.text


def test_dashboard_root_and_assets_served_when_built(tmp_path):
    dist = tmp_path / "dist"
    (dist / "assets").mkdir(parents=True)
    (dist / "index.html").write_text("<!doctype html><title>RF Dashboard</title>", encoding="utf-8")
    (dist / "assets" / "app.js").write_text("console.log('ok')", encoding="utf-8")
    settings = Settings(db_path=str(tmp_path / "rf.sqlite3"), dashboard_dir=str(dist))
    with serve(settings) as c:
        root = c.get("/")
        assert root.status_code == 200
        assert "RF Dashboard" in root.text
        asset = c.get("/assets/app.js")
        assert asset.status_code == 200
        assert "console.log('ok')" in asset.text
        missing = c.get("/nope")
        assert missing.status_code == 404
        assert missing.json()["error"]["code"] == "NOT_FOUND"


def test_snapshot_contract_and_headers(client):
    response = client.get(SNAPSHOT_URL)
    check(SNAPSHOT, response.json(), "snapshot")
    assert response.headers["content-type"] == "application/json"
    etag = response.headers["etag"]
    assert etag.startswith('"snapshot-')
    not_modified = client.get(SNAPSHOT_URL, headers={"If-None-Match": etag})
    assert not_modified.status_code == 304
    assert not_modified.headers["etag"] == etag
    predict(client)
    updated = client.get(SNAPSHOT_URL, headers={"If-None-Match": etag})
    assert updated.status_code == 200
    assert updated.headers["etag"] != etag


def test_stream_delivers_live_messages_and_resumes(client):
    predict(client)
    with client.stream("GET", STREAM_URL) as response:
        assert response.headers["content-type"].startswith("text/event-stream")
        source = events(response)
        assert next(source)[1]["type"] == "heartbeat"
        predict(client, "ALERT", 0.01)
        received = {}
        while "event_upsert" not in received:
            message_id, message = next(source)
            received[message["type"]] = message_id
        assert received["score_update"]
    predict(client, "NORMAL", 0.02)
    with client.stream("GET", STREAM_URL,
                       headers={"Last-Event-ID": received["event_upsert"]}) as response:
        kinds = []
        for _, message in events(response):
            kinds.append(message["type"])
            if message["type"] == "event_closed":
                break
    assert "error" not in kinds


def test_idle_stream_sends_heartbeats_and_unknown_id_requests_resync(client):
    with client.stream("GET", STREAM_URL, headers={"Last-Event-ID": "msg-000043"}) as response:
        source = events(response)
        assert next(source)[1]["type"] == "heartbeat"
        message_id, error = next(source)
        assert (message_id, error["payload"]["code"]) == (None, "RESYNC_REQUIRED")
        assert next(source)[1]["type"] == "heartbeat"


def test_session_change_ends_stream(client):
    with client.stream("GET", STREAM_URL) as response:
        source = events(response)
        next(source)
        body = {"session": SESSION, "sensors": [
            {"sensor_id": "sensor-01", "display_name": "앞쪽 센서", "location": None}]}
        assert client.put("/internal/v1/session", json=body).status_code == 200
        list(source)
    snap = client.get(SNAPSHOT_URL).json()
    assert snap["session"] == SESSION
    assert snap["sensors"][0]["display_name"] == "앞쪽 센서"
    bad = client.put("/internal/v1/session", json={"session": {**SESSION, "mode": "X"}})
    assert bad.status_code == 400


def test_review_api_and_errors(client):
    predict(client, "ALERT")
    event_id = client.get(SNAPSHOT_URL).json()["active_events"][0]["event_id"]
    url, body = f"/api/v1/events/{event_id}/review", load_json("examples/review.request.json")
    response = client.post(url, json=body, headers={"Idempotency-Key": "k"})
    check(REVIEW_RESPONSE, response.json(), "review")

    cases = [
        (client.post(url, json={**body, "extra": 1}), 400, "INVALID_REQUEST"),
        (client.post(url, json={**body, "schema_version": "2.0"}), 400, "INVALID_REQUEST"),
        (client.post(url, content="{"), 400, "INVALID_REQUEST"),
        (client.post("/api/v1/events/none/review", json=body), 404, "EVENT_NOT_FOUND"),
        (client.post(url, json={**body, "note": None}, headers={"Idempotency-Key": "k"}),
         409, "REVIEW_CONFLICT"),
        (client.get("/nope"), 404, "NOT_FOUND"),
    ]
    for response, status, code in cases:
        assert response.status_code == status
        error = response.json()["error"]
        assert set(error) == {"code", "message", "request_id"}
        assert error["code"] == code


def test_invalid_batch_changes_nothing(client):
    good = {"timestamp": iso(time.time()), "sensor_id": "s", "band_name": "b",
            "anomaly_score": 0.5, "state": "NORMAL"}
    response = client.post("/internal/v1/predictions", json=[good, {**good, "state": "X"}])
    assert response.status_code == 400
    assert client.get(SNAPSHOT_URL).json()["sensors"] == []


def test_ingest_token(tmp_path):
    settings = Settings(db_path=str(tmp_path / "rf.sqlite3"), ingest_token="secret")
    with serve(settings) as client:
        for header in ({}, {"Authorization": "Bearer wrong"}):
            assert client.post("/internal/v1/predictions", json=[], headers=header
                               ).status_code == 401
        assert client.post("/internal/v1/predictions", json=[],
                           headers={"Authorization": "Bearer secret"}).status_code == 200
        assert client.get(SNAPSHOT_URL).status_code == 200


def test_id_pw_login_token_ingest_review_and_logout(tmp_path):
    settings = Settings(db_path=str(tmp_path / "rf_auth.sqlite3"), ingest_token="static-secret")
    with serve(settings) as client:
        # Wrong password -> 401
        bad = client.post("/api/v1/auth/login", json={"username": "admin", "password": "wrong"})
        assert bad.status_code == 401
        assert bad.json()["error"]["code"] == "UNAUTHORIZED"

        # Default seeded admin / 1234 -> issues Bearer token
        ok = client.post("/api/v1/auth/login", json={"username": "admin", "password": "1234"})
        assert ok.status_code == 200
        data = ok.json()
        assert data["username"] == "admin"
        assert data["role"] == "ADMIN"
        token = data["token"]
        assert len(token) >= 20
        auth_headers = {"Authorization": f"Bearer {token}"}

        # /api/v1/auth/me validates issued token
        assert client.get("/api/v1/auth/me").status_code == 401
        me = client.get("/api/v1/auth/me", headers=auth_headers)
        assert me.status_code == 200
        assert me.json() == {"username": "admin", "role": "ADMIN"}

        # Login-issued token authorizes /internal/v1/predictions even when RF_INGEST_TOKEN is set
        batch = [{
            "timestamp": iso(time.time()),
            "sensor_id": "hackrf-01",
            "band_name": "2.4GHz",
            "anomaly_score": 0.92,
            "state": "ALERT",
        }]
        for i in range(4):
            batch[0]["timestamp"] = iso(time.time() + i)
            assert client.post("/internal/v1/predictions", json=batch, headers=auth_headers).status_code == 200

        # Reviewing an event with Bearer token records reviewed_by = "admin"
        event_id = client.get(SNAPSHOT_URL).json()["active_events"][0]["event_id"]
        review_body = load_json("examples/review.request.json")
        rev = client.post(f"/api/v1/events/{event_id}/review", json=review_body, headers=auth_headers)
        assert rev.status_code == 200
        check(REVIEW_RESPONSE, rev.json(), "review")
        assert rev.json()["reviewed_by"] == "admin"

        # Logout revokes the token
        out = client.post("/api/v1/auth/logout", headers=auth_headers)
        assert out.status_code == 200
        assert out.json() == {"result": "logged_out"}
        assert client.get("/api/v1/auth/me", headers=auth_headers).status_code == 401
        assert client.post("/internal/v1/predictions", json=[], headers=auth_headers).status_code == 401


def test_demo_serves_examples_without_model():
    with serve(Settings(db_path=":memory:", demo=True, event_source="model")) as client:
        snap = check(SNAPSHOT, client.get(SNAPSHOT_URL).json(), "snapshot")
        assert snap["session"]["mode"] == "REPLAY"
        assert snap["system"]["status"] == "RUNNING"
        assert snap["active_events"][0]["event_id"] == "evt-20261223-0042"
        with client.stream("GET", STREAM_URL) as response:
            for _, message in events(response):
                if message["type"] == "event_upsert":
                    break
        assert message["payload"]["state"] == "ALERT"
        assert client.post("/internal/v1/demo/restart").status_code == 200
        assert client.get(SNAPSHOT_URL).json()["active_events"][0]["state"] == "WATCH"


def test_shutdown_ends_streams_cleanly(client):
    with client.stream("GET", STREAM_URL) as response:
        source = events(response)
        next(source)
        client.server.should_exit = True
        started = time.monotonic()
        list(source)  # 연결이 비정상적으로 끊기면 httpx가 예외를 발생시킨다.
    assert time.monotonic() - started < 1.5
