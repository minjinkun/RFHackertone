from __future__ import annotations

import sqlite3

import pytest
from conftest import EVENT_ID, SESSION, START

from rf_backend.contract import ApiError, iso
from rf_backend.predictions import parse_prediction

ACK = {"schema_version": "1.0", "action": "ACKNOWLEDGE", "note": "확인 예정"}


def test_empty_server_returns_valid_snapshot(h):
    snap = h.service.snapshot()
    assert snap["session"] is None
    assert snap["system"]["status"] == "OFFLINE"
    assert snap["model"]["status"] == "OFFLINE"


# --- 점수 ---


def test_prediction_updates_everything(h):
    assert h.predict(0, "NORMAL", 0.1) == {"applied": 1, "duplicate": 0, "late": 0}
    snap = h.service.snapshot()
    assert snap["system"] == {
        "status": "RUNNING", "overall_state": "NORMAL", "last_update_at": iso(START)}
    assert snap["model"] == {
        "status": "READY", "version": "m1", "last_inference_at": iso(START)}
    assert snap["sensors"][0]["status"] == "ONLINE"
    assert snap["score_history"][0]["anomaly_score"] == 0.1


def test_state_is_never_recomputed_and_null_is_preserved(h):
    h.predict(0, "ALERT", 0.01)
    h.predict(1, "WATCH", None)
    band = h.service.snapshot()["sensors"][0]["bands"][0]
    assert (band["state"], band["anomaly_score"]) == ("WATCH", None)
    assert h.service.snapshot()["system"]["overall_state"] == "WATCH"


def test_duplicate_and_late_predictions(h):
    h.predict(5, "NORMAL", 0.5)
    assert h.predict(5, "NORMAL", 0.5)["duplicate"] == 1
    assert h.predict(2, "ALERT", 0.9)["late"] == 1
    snap = h.service.snapshot()
    assert snap["sensors"][0]["bands"][0]["anomaly_score"] == 0.5
    assert [p["anomaly_score"] for p in snap["score_history"]] == [0.9, 0.5]
    assert snap["active_events"] == []


def test_history_is_bounded_per_series(tmp_path):
    from conftest import Harness

    h = Harness(tmp_path, history_points=3)
    for second in range(6):
        h.predict(second, "NORMAL", 0.1)
        h.predict(second, "NORMAL", 0.2, sensor_id="sensor-02")
    history = h.service.snapshot()["score_history"]
    assert [p["timestamp"] for p in history if p["sensor_id"] == "sensor-01"] == [
        iso(START + s) for s in (3, 4, 5)]
    assert len(history) == 6


@pytest.mark.parametrize("patch", [
    {"anomaly_score": 1.1}, {"anomaly_score": float("nan")}, {"anomaly_score": True},
    {"anomaly_score": "0.5"}, {"state": "DANGER"}, {"state": None}, {"sensor_id": ""},
    {"timestamp": "2026-12-23T13:20:15"}, {"timestamp": 5}, {"strongest_features": "x"},
])
def test_invalid_predictions_are_rejected(patch):
    valid = {"timestamp": iso(START), "sensor_id": "s", "band_name": "b",
             "anomaly_score": 0.5, "state": "NORMAL"}
    parse_prediction(valid)
    with pytest.raises(ApiError) as error:
        parse_prediction({**valid, **patch})
    assert error.value.status == 400


def test_missing_score_is_not_treated_as_null():
    with pytest.raises(ApiError):
        parse_prediction({"timestamp": iso(START), "sensor_id": "s", "band_name": "b",
                          "state": "NORMAL"})


def test_future_timestamp_is_rejected(h):
    with pytest.raises(ApiError, match="future"):
        h.service.ingest_predictions([parse_prediction({
            "timestamp": iso(START + 3600), "sensor_id": "s", "band_name": "b",
            "anomaly_score": 0.5, "state": "NORMAL"})])


# --- A의 상태에서 이벤트 생성 ---


def test_event_lifecycle_from_states(h):
    h.predict(0, "NORMAL")
    h.predict(1, "OBSERVE", 0.96, strongest_features=["occupancy_ratio", "custom"])
    h.predict(4, "ALERT", 0.999)
    snap = h.service.snapshot()
    [event] = snap["active_events"]
    assert (event["state"], event["duration_seconds"]) == ("ALERT", 3)
    assert snap["summary"]["active_event_count"] == 1

    h.predict(9, "NORMAL", 0.2)
    snap = h.service.snapshot()
    [closed] = snap["recent_events"]
    assert snap["active_events"] == []
    assert closed["event_id"] == event["event_id"]
    assert (closed["status"], closed["state"]) == ("RESOLVED", "ALERT")
    assert closed["ended_at"] == iso(START + 9)

    h.predict(10, "WATCH")
    assert h.service.snapshot()["active_events"][0]["event_id"] != event["event_id"]
    assert [m["type"] for m in h.log() if m["type"].startswith("event")] == [
        "event_upsert", "event_upsert", "event_closed", "event_upsert"]


def test_channels_have_separate_events(h):
    h.predict(1, "WATCH")
    h.predict(1, "WATCH", band_name="ble")
    h.predict(1, "WATCH", sensor_id="sensor-02")
    h.predict(2, "NORMAL", band_name="ble")
    assert len(h.service.snapshot()["active_events"]) == 2


def test_derive_mode_rejects_model_events(h, examples):
    with pytest.raises(ApiError) as error:
        h.send(examples["upsert"])
    assert error.value.code == "EVENT_SOURCE_MISMATCH"


# --- A가 직접 보낸 이벤트 ---


def test_example_messages(hm, examples):
    for name in ("score", "upsert", "closed"):
        assert hm.send(examples[name]) == "applied"
    snap = hm.service.snapshot()
    assert snap["active_events"] == []
    assert snap["recent_events"][0]["event_id"] == EVENT_ID
    # 리뷰 요청이 없었으므로 모델이 보낸 ACKNOWLEDGED를 사용하지 않는다.
    assert snap["recent_events"][0]["review_status"] == "UNREVIEWED"


def test_upsert_is_idempotent_and_ordered(hm, examples):
    hm.send(examples["upsert"])
    assert hm.send(examples["upsert"], updated_at="2026-12-23T13:20:18Z",
                   state="WATCH") == "ignored"
    [event] = hm.service.snapshot()["active_events"]
    assert event["state"] == "ALERT"


def test_same_message_id_is_applied_once(hm, examples):
    hm.time = START + 10
    assert hm.service.ingest_message(examples["upsert"]) == "applied"
    count = len(hm.log())
    assert hm.service.ingest_message(examples["upsert"]) == "duplicate"
    assert len(hm.log()) == count


def test_closed_event_never_reopens_and_late_close_still_closes(hm, examples):
    hm.send(examples["upsert"], updated_at="2026-12-23T13:20:21Z")
    hm.send(examples["closed"], updated_at="2026-12-23T13:20:20Z")
    assert hm.log("event_closed")[0]["payload"]["updated_at"] == "2026-12-23T13:20:21.000Z"
    hm.time = START + 60
    assert hm.send(examples["upsert"], updated_at="2026-12-23T13:21:00Z") == "ignored"
    assert hm.service.snapshot()["active_events"] == []


# --- 리뷰 ---


def test_review_changes_only_review_status(h):
    h.predict(1, "ALERT")
    [before] = h.service.snapshot()["active_events"]
    response = h.service.review(before["event_id"], ACK, "k1")
    assert response["review_status"] == "ACKNOWLEDGED"
    assert h.service.snapshot()["active_events"] == [{**before, "review_status": "ACKNOWLEDGED"}]
    assert h.log("event_upsert")[-1]["payload"]["review_status"] == "ACKNOWLEDGED"
    h.predict(2, "ALERT")
    h.predict(3, "NORMAL")
    [closed] = h.service.snapshot()["recent_events"]
    assert closed["review_status"] == "ACKNOWLEDGED"


def test_review_of_closed_event_does_not_reopen_it(h):
    h.predict(1, "ALERT")
    h.predict(2, "NORMAL")
    event_id = h.service.snapshot()["recent_events"][0]["event_id"]
    h.service.review(event_id, {**ACK, "action": "DISMISS"}, None)
    assert h.log()[-1]["type"] == "event_closed"
    reset = h.service.review(event_id, {**ACK, "action": "RESET", "note": None}, None)
    assert (reset["review_status"], reset["reviewed_at"]) == ("UNREVIEWED", None)


def test_review_idempotency(h):
    h.predict(1, "ALERT")
    event_id = h.service.snapshot()["active_events"][0]["event_id"]
    first = h.service.review(event_id, ACK, "k1")
    count = len(h.log())
    h.time += 5
    assert h.service.review(event_id, ACK, "k1") == first
    assert len(h.log()) == count
    with pytest.raises(ApiError) as error:
        h.service.review(event_id, {**ACK, "action": "DISMISS"}, "k1")
    assert (error.value.status, error.value.code) == (409, "REVIEW_CONFLICT")


# --- 장애와 복구 ---


def test_silence_marks_sensor_and_model(h):
    h.predict(0, "ALERT")
    h.time = START + 6
    h.service.tick()
    snap = h.service.snapshot()
    assert (snap["sensors"][0]["status"], snap["system"]["status"]) == ("STALE", "DEGRADED")
    assert snap["sensors"][0]["last_seen_at"] == iso(START)
    h.time = START + 31
    h.service.tick()
    snap = h.service.snapshot()
    assert snap["sensors"][0]["status"] == "OFFLINE"
    assert (snap["model"]["status"], snap["system"]["status"]) == ("OFFLINE", "OFFLINE")
    # 연결이 끊겼다고 경고를 정상으로 바꾸지 않는다.
    assert snap["system"]["overall_state"] == "ALERT"
    assert len(snap["active_events"]) == 1
    count = len(h.log())
    h.service.tick()
    assert len(h.log()) == count
    h.predict(32, "ALERT")
    assert h.service.snapshot()["system"]["status"] == "RUNNING"


def test_sensor_error_message_is_forwarded(h, examples):
    h.predict(0, "NORMAL")
    message = {**examples["score"], "type": "sensor_status", "payload": {}}
    h.send(message, sensor_id="sensor-01", status="ERROR", last_seen_at=None,
           error_message="SDR 연결 오류")
    assert h.log("sensor_status")[-1]["payload"]["error_message"] == "SDR 연결 오류"
    assert h.service.snapshot()["system"]["status"] == "DEGRADED"


def test_restart_restores_snapshot_and_replay(h):
    h.service.set_session(SESSION, [
        {"sensor_id": "sensor-01", "display_name": "앞쪽 센서", "location": "교실 앞쪽"}])
    h.predict(0, "WATCH")
    h.predict(1, "ALERT")
    event_id = h.service.snapshot()["active_events"][0]["event_id"]
    h.service.review(event_id, ACK, "k1")
    before, log = h.service.snapshot(), h.log()
    h.restart()
    assert h.service.snapshot() == before
    assert h.log() == log
    assert h.service.resume_from(log[0]["message_id"]) == (h.service.log_end() - len(log) + 1,
                                                           False)
    h.predict(2, "ALERT")
    assert h.service.snapshot()["active_events"][0]["event_id"] == event_id


def test_failed_change_leaves_no_partial_state(h, monkeypatch):
    h.predict(0, "NORMAL")
    before, log = h.service.snapshot(), h.log()

    def broken(*args, **kwargs):
        raise sqlite3.OperationalError("disk full")

    with monkeypatch.context() as patch:
        patch.setattr(h.service, "_derive_event", broken)
        with pytest.raises(sqlite3.OperationalError):
            h.service.ingest_predictions([parse_prediction({
                "timestamp": iso(START), "sensor_id": "new", "band_name": "b",
                "anomaly_score": 0.5, "state": "ALERT"})])
    assert h.service.snapshot() == before
    assert h.log() == log


def test_clock_moving_backwards_keeps_emitted_at_ordered(h):
    h.predict(10, "NORMAL")
    h.predict(5, "NORMAL")
    emitted = [m["emitted_at"] for m in h.log()]
    assert emitted == sorted(emitted)
    assert h.service.snapshot()["generated_at"] >= emitted[-1]


def test_log_pruning_reports_gap(tmp_path):
    from conftest import Harness

    h = Harness(tmp_path, log_messages=5)
    h.predict(0, "NORMAL")
    first = h.log()[0]["message_id"]
    for second in range(1, 10):
        h.predict(second, "NORMAL")
    assert len(h.log()) == 5
    assert h.service.resume_from(first)[1] is True
    assert h.service.resume_from(h.log()[0]["message_id"])[1] is False
    assert h.service.resume_from("msg-other-00000001")[1] is True


def test_new_session_starts_clean(h):
    h.service.set_session(SESSION)
    h.predict(1, "ALERT")
    old = h.log()[0]["message_id"]
    generation = h.service.generation
    h.service.set_session({**SESSION, "session_id": "exam-2"})
    snap = h.service.snapshot()
    assert snap["sensors"] == snap["active_events"] == snap["score_history"] == []
    assert h.service.generation == generation + 1
    assert h.service.resume_from(old)[1] is True
