"""A의 실제 이벤트 코드와 HTTP 서버를 연결한 통합 테스트. 점수는 합성값이다."""

from __future__ import annotations

import copy
import time
from datetime import UTC, datetime, timedelta

import pytest
from conftest import SESSION, START
from test_api import SNAPSHOT_URL, STREAM_URL, events, serve

from rf_backend.config import Settings
from rf_backend.contract import SNAPSHOT, check, load_json

FINISHED = {**SESSION, "status": "FINISHED"}
SENSORS = ("sensor-01", "sensor-02")


def bands(snap):
    return {(s["sensor_id"], b["band_name"]): b["state"]
            for s in snap["sensors"] for b in s["bands"]}


@pytest.mark.parametrize("source", ["model", "derive"])
def test_snapshot_reports_event_source(tmp_path, source):
    with serve(Settings(db_path=str(tmp_path / "rf.sqlite3"), event_source=source)) as client:
        response = client.get(SNAPSHOT_URL)
        assert response.headers["x-rf-event-source"] == source
        check(SNAPSHOT, response.json(), "snapshot")


# --- 세션 종료 ---


def test_finished_session_clears_only_bands_without_active_event(hm, examples):
    hm.service.set_session(SESSION)
    hm.predict(1, "ALERT")
    hm.predict(1, "ALERT", band_name="ble")
    hm.send(examples["upsert"])
    hm.send(examples["upsert"], event_id="evt-ble", band_name="ble")
    hm.send(examples["closed"])
    # 세션이 진행 중이면 A의 마지막 상태를 그대로 보여 준다.
    assert bands(hm.service.snapshot())["sensor-01", "wifi-2g"] == "ALERT"

    history = hm.service.snapshot()["score_history"]
    hm.service.set_session(FINISHED)
    snap = hm.service.snapshot()
    assert bands(snap) == {("sensor-01", "wifi-2g"): "NORMAL", ("sensor-01", "ble"): "ALERT"}
    assert snap["system"]["overall_state"] == "ALERT"
    assert [e["event_id"] for e in snap["active_events"]] == ["evt-ble"]

    generation = hm.service.generation
    hm.send(examples["closed"], event_id="evt-ble", band_name="ble")
    snap = hm.service.snapshot()
    assert set(bands(snap).values()) == {"NORMAL"}
    assert snap["system"]["overall_state"] == "NORMAL"
    assert hm.log("system_status")[-1]["payload"]["overall_state"] == "NORMAL"
    assert hm.service.generation == generation + 1
    assert snap["score_history"] == history
    hm.restart()
    assert hm.service.snapshot()["system"]["overall_state"] == "NORMAL"


@pytest.mark.parametrize("fixture", ["h", "hm"])
def test_late_score_after_finish_does_not_raise_alert(fixture, request):
    h = request.getfixturevalue(fixture)
    h.service.set_session(SESSION)
    h.predict(1, "NORMAL", 0.1)
    h.service.set_session(FINISHED)
    assert h.predict(2, "ALERT")["applied"] == 1
    snap = h.service.snapshot()
    assert snap["system"]["overall_state"] == "NORMAL"
    assert (bands(snap)["sensor-01", "wifi-2g"], snap["active_events"]) == ("NORMAL", [])
    assert snap["score_history"][-1]["state"] == "ALERT"
    assert all(m["payload"]["state"] != "ALERT" for m in h.log("score_update"))


def test_derive_event_stays_until_normal_after_finish(h):
    h.service.set_session(SESSION)
    h.predict(1, "ALERT")
    h.service.set_session(FINISHED)
    assert h.service.snapshot()["system"]["overall_state"] == "ALERT"
    h.predict(2, "NORMAL", 0.1)
    snap = h.service.snapshot()
    assert (snap["active_events"], len(snap["recent_events"])) == ([], 1)
    assert snap["system"]["overall_state"] == "NORMAL"


def test_repeated_session_request_keeps_streams(hm):
    sensor = {"sensor_id": "sensor-01", "display_name": "앞쪽 센서", "location": None}
    hm.service.set_session(SESSION, [sensor])
    before = hm.service.generation, len(hm.log())
    hm.service.set_session(SESSION, [sensor])
    assert (hm.service.generation, len(hm.log())) == before
    hm.service.set_session(SESSION, [{**sensor, "location": "앞"}])
    assert hm.service.generation == before[0] + 1


def test_resent_scores_do_not_roll_back_model_version(hm):
    hm.predict(1, "NORMAL", model_version="m1")
    hm.predict(3, "NORMAL", model_version="m2")
    generation = hm.service.generation
    hm.predict(1, "NORMAL", model_version="m1")
    hm.predict(2, "NORMAL", model_version="m1")
    assert hm.service.snapshot()["model"]["version"] == "m2"
    assert hm.service.generation == generation
    assert hm.time == START + 2


# --- 전체 흐름 ---


def test_two_sensor_event_from_watch_to_finished_session(tmp_path):
    pytest.importorskip("rfhackertone", reason="A 모델 패키지가 필요하다")
    from rfhackertone.model.events import DashboardEvents
    from rfhackertone.model.pipeline import ScoredWindow, frames
    from rfhackertone.model.thresholds import policy_from_alert_threshold

    start = datetime.fromtimestamp(int(time.time()) - 30, UTC)
    # 0.99는 ALERT 임계값 0.995보다 낮으므로 각 센서는 WATCH까지만 올라간다.
    windows = [ScoredWindow(start + timedelta(seconds=i), SESSION["session_id"], s, "wifi-2g", 0.99)
               for i in range(12) for s in SENSORS]
    adapter = DashboardEvents("rf-test-1")
    steps = []
    for frame in frames(windows, policy_from_alert_threshold(0.995)):
        scores = [{
            "timestamp": w.timestamp.isoformat(), "sensor_id": w.sensor_id,
            "band_name": w.band_name, "anomaly_score": w.score, "state": t.current.name,
            "model_version": adapter.version,
        } for w, t in frame.updates]
        # A는 이벤트 사전을 계속 갱신하므로 보낼 시점의 값을 복사한다.
        steps.append((scores, [copy.deepcopy(m) for m in adapter.apply(frame)
                               if m["type"] != "score_update"]))
    [closing] = adapter.finish(SESSION["session_id"])
    first = next(i for i, (_, messages) in enumerate(steps) if messages)
    assert {s["state"] for s in steps[first][0]} == {"WATCH"}

    settings = Settings(
        db_path=str(tmp_path / "rf.sqlite3"), event_source="model", heartbeat_s=0.2)
    received: list[dict] = []

    def post(client, path, body, expected):
        response = client.post(f"/internal/v1/{path}", json=body)
        assert response.status_code == 200, response.text
        assert response.json() == expected

    def send(client, step, result="applied"):
        counts = {"applied": 0, "duplicate": 0, "late": 0, result: 2}
        post(client, "predictions", step[0], counts)
        for message in step[1]:
            post(client, "messages", message, {"result": result})

    def read(client, until, last_id=None):
        """조건에 맞는 메시지까지 받고 연결을 끊는다. 마지막 SSE ID를 반환한다."""
        headers = {"Last-Event-ID": last_id} if last_id else {}
        with client.stream("GET", STREAM_URL, headers=headers) as response:
            for message_id, message in events(response):
                assert message["type"] != "error"
                if message_id:
                    last_id = message_id
                    received.append(message)
                    if until(message):
                        return last_id
        raise AssertionError("stream ended early")

    def is_event(kind, **fields):
        return lambda m: m["type"] == kind and fields.items() <= m["payload"].items()

    with serve(settings) as client:
        assert client.get(SNAPSHOT_URL).headers["x-rf-event-source"] == "model"
        client.put("/internal/v1/session", json={"session": SESSION})
        for step in steps[:first]:
            send(client, step)
        last_id = f"msg-{client.server._service.epoch}-{client.server._service.log_end():08d}"

        send(client, steps[first])
        last_id = read(client, is_event("event_upsert"), last_id)
        snap = client.get(SNAPSHOT_URL).json()
        [event] = snap["active_events"]
        assert (event["state"], event["sensor_ids"]) == ("ALERT", list(SENSORS))
        assert set(bands(snap).values()) == {"WATCH"}
        assert snap["system"]["overall_state"] == "ALERT"
        assert snap["model"]["version"] == "rf-test-1"

        # 응답을 받지 못한 A가 같은 요청을 다시 보내도 새 메시지가 생기지 않는다.
        before = client.server._service.log_end()
        send(client, steps[first], "duplicate")
        assert client.server._service.log_end() == before

        review = client.post(
            f"/api/v1/events/{event['event_id']}/review",
            json=load_json("examples/review.request.json"), headers={"Idempotency-Key": "k1"})
        assert review.json()["review_status"] == "ACKNOWLEDGED"

    # 서버가 재시작되어도 마지막 ID부터 빠짐없이 이어서 받는다.
    with serve(settings) as client:
        for step in steps[first + 1:]:
            send(client, step)
        post(client, "messages", closing, {"result": "applied"})
        post(client, "messages", closing, {"result": "duplicate"})
        last_id = read(client, is_event("event_closed"), last_id)
        assert client.get(SNAPSHOT_URL).json()["system"]["overall_state"] == "WATCH"

        with client.stream("GET", STREAM_URL) as response:
            source = events(response)
            next(source)
            for _ in range(2):  # 종료 요청도 다시 보낼 수 있다.
                assert client.put(
                    "/internal/v1/session", json={"session": FINISHED}).status_code == 200
            list(source)
        read(client, is_event("system_status", overall_state="NORMAL"), last_id)

        snap = check(SNAPSHOT, client.get(SNAPSHOT_URL).json(), "snapshot")
        assert snap["session"] == FINISHED
        assert snap["system"]["overall_state"] == "NORMAL"
        assert set(bands(snap).values()) == {"NORMAL"}
        assert snap["active_events"] == []
        [closed] = snap["recent_events"]
        assert closed["event_id"] == event["event_id"]
        assert (closed["state"], closed["review_status"]) == ("ALERT", "ACKNOWLEDGED")
        assert snap["model"]["version"] == "rf-test-1"
        assert len(snap["score_history"]) == len(windows)

    ids = [m["message_id"] for m in received]
    assert len(ids) == len(set(ids))
    numbers = [int(i.rsplit("-", 1)[1]) for i in ids]
    assert numbers == list(range(numbers[0], numbers[0] + len(numbers)))
    upserts = [m["payload"] for m in received if m["type"] == "event_upsert"]
    assert {e["event_id"] for e in upserts} == {event["event_id"]}
    # A는 항상 UNREVIEWED를 보내지만 저장된 리뷰가 유지된다.
    assert [e["review_status"] for e in upserts][1:] == ["ACKNOWLEDGED"] * (len(upserts) - 1)
