"""학습용 DB 테스트. 모든 특징값은 합성값이다."""

from __future__ import annotations

import copy
import hashlib
import json
import random
import sqlite3
import threading
import time
from pathlib import Path

import pytest
from conftest import SESSION
from test_api import SNAPSHOT_URL, serve

from rf_backend import training_admin
from rf_backend.config import REPO_ROOT, Settings
from rf_backend.contract import FEATURE_WINDOW, SNAPSHOT, ApiError, check, iso, parse_time
from rf_backend.training import (
    FEATURES,
    TrainingStore,
    backup,
    open_db,
    restore,
    verify,
)

T0 = parse_time("2026-12-23T01:00:00Z")
API = "/internal/v1/training"
EXAMPLE = (REPO_ROOT / "contracts/examples/model.feature-windows.jsonl").read_text()


def window(i=0, *, session="s1", sensor="sensor-01", band="wifi-2g", phase="BASELINE_EMPTY",
           truth="NORMAL", **features):
    noise = random.Random(f"{session}{sensor}{band}{i}")
    record = copy.deepcopy(json.loads(EXAMPLE.splitlines()[0]))
    record |= {"sample_id": f"{sensor}-{band}-{i}", "timestamp": iso(T0 + i), "sensor_id": sensor}
    record["band"]["name"] = band
    record["features"] |= {"mean_rssi_dbm": -82 + noise.random(),
                           "occupancy_ratio": 0.04 + noise.random() / 100, **features}
    record["collection"] = {
        "session_id": session, "phase": phase, "scenario": None, "ground_truth": truth}
    return record


@pytest.fixture
def path(tmp_path):
    return str(tmp_path / "rf_training.sqlite3")


@pytest.fixture
def store(path):
    item = TrainingStore(path)
    yield item
    item.close()


def settings(tmp_path, **extra):
    return Settings(**{"db_path": str(tmp_path / "rf.sqlite3"), "training_min_free_mb": 0,
                       "training_db_path": str(tmp_path / "rf_training.sqlite3"), **extra})


@pytest.fixture
def client(tmp_path):
    with serve(settings(tmp_path)) as c:
        yield c


def code(call, *args, **kwargs):
    with pytest.raises(ApiError) as caught:
        call(*args, **kwargs)
    return caught.value.code


def exported(store, dataset):
    lines, position = [], 0
    while page := store.export_page(dataset["dataset_id"], position):
        lines += page
        position += len(page)
    return [json.loads(line) for line in lines]


# --- 저장과 중복 방지 ---


def test_round_trip_matches_contract(store):
    rows = [json.loads(line) for line in EXAMPLE.splitlines()]
    assert store.ingest(rows)["accepted"] == len(rows)
    found = [w["record"] for w in store.windows({})["windows"]]
    assert found == rows
    for record in found:
        check(FEATURE_WINDOW, record, "window")
    names = {r[0] for r in store.db.execute("SELECT name FROM sqlite_master WHERE type='table'")}
    assert {"collection_sessions", "feature_windows", "sensor_metadata", "data_labels",
            "datasets", "dataset_samples"} <= names


def test_duplicates_and_conflicts(store):
    row = window()
    assert store.ingest([row, row])["duplicate"] == 1
    # 같은 시각을 다른 표기로 보내도 중복이다.
    assert store.ingest([{**row, "timestamp": "2026-12-23T10:00:00+09:00"}])["duplicate"] == 1
    changed = window(mean_rssi_dbm=-10.0)
    result = store.ingest([changed, {**row, "sample_id": "other"}, window(1)])
    assert [e["code"] for e in result["errors"]] == ["WINDOW_CONFLICT"] * 2
    assert result["accepted"] == 1
    assert store.windows({})["windows"][0]["record"] == row
    # sample_id는 세션이 다르면 겹쳐도 된다.
    assert store.ingest([window(session="s2")])["accepted"] == 1


def test_bad_rows_are_recorded_but_do_not_block_others(store):
    def broken(path, value):
        row = window(5)
        target = row
        for key in path[:-1]:
            target = target[key]
        target[path[-1]] = value
        return row

    missing = window(5)
    del missing["features"]["burst_count"]
    bad = [
        missing, "text", None, broken(["features", "iq"], [1, 2]),
        broken(["features", "mean_rssi_dbm"], None), broken(["features", "burst_count"], 1.0),
        broken(["features", "burst_count"], 2**64), broken(["features", "occupancy_ratio"], 1.1),
        broken(["features", "mean_rssi_dbm"], 10**400), broken(["timestamp"], "2026-12-23"),
        broken(["band", "start_mhz"], 9999), broken(["sensor_id"], " "),
        broken(["sensor_id"], "\ud800"), broken(["collection", "phase"], "EXAM"),
    ]
    for _ in range(2):  # 재전송해도 오류 기록은 늘지 않는다.
        result = store.ingest([*bad, window(6)])
        assert [e["index"] for e in result["errors"]] == list(range(len(bad)))
    assert store.stats({})["rejected_by_code"] == {"INVALID_REQUEST": len(bad)}
    assert store.stats({})["window_count"] == 1


def test_band_and_config_are_fixed_within_session(store):
    store.put_session({"session_id": "s1", "source": "SYNTHETIC", "config": {"fft": 1024}})
    store.ingest([window()])
    other = window(1)
    other["window_seconds"] = 4.0
    assert store.ingest([other])["errors"][0]["code"] == "CHANNEL_SPEC_CONFLICT"
    assert code(store.put_session, {"session_id": "s1", "config": {"fft": 2048}}
                ) == "SESSION_CONFLICT"
    assert code(store.put_session, {"session_id": "s1", "source": "REAL"}) == "SESSION_CONFLICT"
    saved = store.put_session({"session_id": "s1", "config": {"fft": 1024}, "note": "야간"})
    assert (saved["note"], saved["source"], saved["window_count"]) == ("야간", "SYNTHETIC", 1)


def test_sensor_metadata(store):
    body = {"session_id": "s1", "sensor_id": "a", "antenna": "omni",
            "position": {"x_m": 0, "y_m": 1.5, "z_m": None}, "settings": {"gain_db": 20}}
    saved = store.put_sensor(body)
    assert (saved["position"], saved["settings"]) == (body["position"], body["settings"])
    assert store.put_sensor({"session_id": "s1", "sensor_id": "a", "location": "앞"}
                            )["antenna"] == "omni"
    assert code(store.put_sensor, {**body, "iq": []}) == "INVALID_REQUEST"


# --- 라벨 ---


def event(status="DISMISSED", *, state="RESOLVED", sensors=("sensor-01",)):
    return {"session_id": "s1", "reviewed_at": iso(T0 + 9), "note": "허용 장비", "event": {
        "event_id": "evt-1", "status": state, "state": "ALERT", "review_status": status,
        "started_at": iso(T0 + 2), "updated_at": iso(T0 + 4),
        "ended_at": iso(T0 + 4) if state == "RESOLVED" else None, "anomaly_score": 0.99,
        "band_name": "wifi-2g", "sensor_ids": list(sensors), "reason_codes": []}}


def truths(store):
    return [w["record"]["collection"]["ground_truth"] for w in store.windows({})["windows"]]


def test_live_data_is_unknown_until_a_person_verifies(store):
    # C가 LIVE를 NORMAL로 보내도 검증 전에는 정상으로 쓰지 않는다.
    store.ingest([window(i, phase="LIVE", truth="NORMAL") for i in range(6)])
    assert truths(store) == ["UNKNOWN"] * 6
    assert store.sync_candidates([event()]) == {"candidates": 1, "withdrawn": 0}
    assert truths(store) == ["UNKNOWN"] * 6
    assert code(store.create_dataset, {"name": "d"}) == "EMPTY_DATASET"

    [label] = store.labels(status="CANDIDATE")
    assert (label["label"], label["window_count"]) == ("UNKNOWN", 3)
    decide = {"status": "VERIFIED", "verified_by": "검토자"}
    assert code(store.decide_label, label["label_id"], decide) == "INVALID_REQUEST"
    store.decide_label(label["label_id"], {**decide, "label": "NORMAL"})
    assert truths(store) == ["UNKNOWN"] * 2 + ["NORMAL"] * 3 + ["UNKNOWN"]
    # 다시 동기화하거나 기각을 취소해도 사람이 판정한 라벨은 그대로다.
    store.sync_candidates([event()])
    store.sync_candidates([event("UNREVIEWED")])
    assert store.labels()[0]["status"] == "VERIFIED"


def test_candidate_lifecycle(store):
    store.sync_candidates([event(state="ACTIVE", sensors=("sensor-01", "sensor-02"))])
    first, second = store.labels()
    decide = {"status": "REJECTED", "verified_by": "검토자"}
    assert code(store.decide_label, first["label_id"], decide) == "EVENT_ACTIVE"
    assert store.sync_candidates([event("UNREVIEWED")])["withdrawn"] == 2
    assert code(store.decide_label, first["label_id"], decide) == "LABEL_WITHDRAWN"
    store.sync_candidates([event(sensors=("sensor-01", "sensor-02"))])
    assert store.decide_label(second["label_id"], decide)["status"] == "REJECTED"
    assert store.sync_candidates([event("ACKNOWLEDGED")]) == {"candidates": 0, "withdrawn": 1}


def test_manual_label_overrides_and_latest_wins(store):
    store.ingest([window(i, phase="LIVE", truth="UNKNOWN") for i in range(4)])
    body = {"session_id": "s1", "sensor_id": "sensor-01", "band_name": "wifi-2g",
            "start_at": iso(T0 + 1), "end_at": iso(T0 + 2), "verified_by": "검토자"}
    store.add_label({**body, "label": "NORMAL"})
    store.add_label({**body, "label": "ANOMALY", "end_at": iso(T0 + 1)})
    assert truths(store) == ["UNKNOWN", "ANOMALY", "NORMAL", "UNKNOWN"]
    assert code(store.add_label, {**body, "label": "NORMAL", "sensor_id": "x"}
                ) == "WINDOWS_NOT_FOUND"
    assert code(store.add_label, {**body, "label": "UNKNOWN"}) == "INVALID_REQUEST"


# --- 통계 ---


def test_stats_report_quality_problems(store):
    store.ingest([
        window(0), window(1), window(5),
        window(6, mean_rssi_dbm=0.0, max_rssi_dbm=-60.0),
        window(7, phase="INJECTED_ANOMALY", truth="ANOMALY"),
        window(20, phase="LIVE", truth="UNKNOWN"),
        window(0, sensor="sensor-02", phase="VALIDATION_NORMAL", truth="UNKNOWN"),
    ])
    stats = store.stats({})
    assert stats["quality"] == {
        "gaps": 2, "normal_anomaly_overlaps": 1, "mean_above_max_rssi": 1, "zero_dbm_values": 1,
        "phase_truth_mismatches": 1, "unverified_live": 1}
    assert stats["by_phase"]["BASELINE_EMPTY"] == 4
    assert [c["window_count"] for c in stats["channels"]] == [6, 1]
    assert store.stats({"sensor_ids": ["sensor-02"]})["window_count"] == 1


# --- 데이터셋 ---


def test_dataset_versions_are_frozen(store):
    store.ingest([window(i, session=s) for s in ("s1", "s2") for i in range(3)])
    store.ingest([window(9, phase="LIVE", truth="UNKNOWN")])
    created = store.create_dataset({"name": "base", "created_by": "A"})
    first = created["dataset"]
    assert (created["result"], first["version"], first["sample_count"]) == ("created", 1, 6)
    assert store.create_dataset({"name": "base"})["result"] == "unchanged"
    before = exported(store, first)
    # 서로 다른 세션에서 겹친 sample_id는 세션 ID로 구분한다.
    assert before[0]["sample_id"].startswith("s1:")
    assert len({r["sample_id"] for r in before}) == 6

    store.add_label({"session_id": "s1", "sensor_id": "sensor-01", "band_name": "wifi-2g",
                     "start_at": iso(T0), "end_at": iso(T0), "label": "ANOMALY",
                     "verified_by": "검토자"})
    second = store.create_dataset({"name": "base"})["dataset"]
    assert second["version"] == 2
    assert exported(store, first) == before
    assert exported(store, second)[0]["collection"]["ground_truth"] == "ANOMALY"
    with pytest.raises(sqlite3.IntegrityError):
        store.db.execute("DELETE FROM feature_windows")


def test_dataset_refuses_unusable_mixes(store):
    store.put_session({"session_id": "s1", "source": "SYNTHETIC"})
    store.ingest([window(), window(session="s2")])
    assert code(store.create_dataset, {"name": "d"}) == "MIXED_SOURCES"
    body = {"name": "d", "filters": {"sources": ["SYNTHETIC"]}}
    assert store.create_dataset(body)["dataset"]["summary"]["by_source"] == {"SYNTHETIC": 1}
    other = window(session="s3")
    other["band"]["end_mhz"] = 2500.0
    store.ingest([other])
    body = {"name": "d", "filters": {"session_ids": ["s2", "s3"]}}
    assert code(store.create_dataset, body) == "CHANNEL_SPEC_CONFLICT"
    assert len(store.datasets()) == 1


def test_model_trains_on_export(client, tmp_path):
    """A의 로더와 학습 코드가 내보낸 파일을 수정 없이 사용한다."""
    dataset = pytest.importorskip("rfhackertone.model.dataset")
    registry = pytest.importorskip("rfhackertone.model.registry")
    rows = [window(i, sensor=s, session=f"night-{i // 25}")
            for i in range(50) for s in ("sensor-01", "sensor-02")]
    body = "\n".join(map(json.dumps, rows))
    response = client.post(f"{API}/windows", content=body,
                           headers={"Content-Type": "application/x-ndjson"})
    assert response.json() == {"accepted": 100, "duplicate": 0, "rejected": 0, "errors": []}
    assert client.post(f"{API}/datasets", json={"name": "train"}).status_code == 201
    response = client.get(f"{API}/datasets/train/1/export")
    assert hashlib.sha256(response.content).hexdigest() == response.headers["x-dataset-sha256"]
    target = tmp_path / "train.jsonl"
    target.write_bytes(response.content)
    records = dataset.load_jsonl(target)
    assert len(records) == int(response.headers["x-dataset-samples"]) == 100
    model = registry.ChannelModelRegistry(candidate="robust").fit(records)
    assert len(model.channel_keys) == 2


# --- HTTP ---


def test_realtime_and_query_api(client):
    url = f"{API}/windows"
    assert client.post(url, json=window()).json() == {"result": "accepted"}
    assert client.post(url, json=window()).json() == {"result": "duplicate"}
    assert client.post(url, json=window(mean_rssi_dbm=-1.0)).status_code == 409
    bad = client.post(url, json={**window(1), "iq": []})
    assert (bad.status_code, bad.json()["error"]["code"]) == (400, "INVALID_REQUEST")
    text = json.dumps(window(2)) + "\n{bad\n" + json.dumps(window(3)).replace("0.71", "NaN")
    mixed = client.post(url, content=text, headers={"Content-Type": "application/x-ndjson"})
    assert (mixed.json()["accepted"], mixed.json()["rejected"]) == (1, 2)
    client.post(url, json=[window(i, band="ble", phase="LIVE") for i in range(3)])

    def count(**params):
        response = client.get(url, params=params)
        assert response.status_code == 200, response.text
        return len(response.json()["windows"])

    assert count() == 5
    assert count(band_name="ble") == count(phase="LIVE") == count(ground_truth="UNKNOWN") == 3
    assert count(session_id="s1", sensor_id="sensor-01", band_name=["ble", "wifi-2g"]) == 5
    assert count(start=iso(T0 + 1), end=iso(T0 + 2)) == 1
    # 01:00Z는 서울에서 같은 날 10시이고, 뉴욕에서는 전날이다.
    assert count(date="2026-12-23", tz="Asia/Seoul") == 5
    assert count(date="2026-12-23", tz="America/New_York") == 0
    page = client.get(url, params={"limit": 3}).json()
    rest = client.get(url, params={"limit": 3, "after": page["next"]}).json()
    assert (len(page["windows"]), len(rest["windows"]), rest["next"]) == (3, 2, None)
    for params in ({"sensor": "x"}, {"phase": "X"}, {"date": "x"}, {"tz": "UTC"},
                   {"start": "2026-12-23"}, {"limit": "-1"}, {"date": "2026-12-23", "tz": "../x"}):
        assert client.get(url, params=params).status_code == 400, params
    assert client.post(url, json=[window()] * 5001).status_code == 400
    assert client.post(url, content=b"x" * (8 * 1024 * 1024 + 1)).status_code == 413


def test_dismissed_event_links_to_windows(client):
    now = time.time() - 60
    client.put("/internal/v1/session", json={"session": SESSION})
    rows = []
    for i, state in enumerate(["NORMAL", "ALERT", "ALERT", "NORMAL", "NORMAL"]):
        row = window(i, session=SESSION["session_id"], phase="LIVE", truth="UNKNOWN")
        row["timestamp"] = iso(now + i)
        rows.append(row)
        client.post("/internal/v1/predictions", json={
            "timestamp": row["timestamp"], "sensor_id": "sensor-01", "band_name": "wifi-2g",
            "anomaly_score": 0.9, "state": state})
    client.post(f"{API}/windows", json=rows)
    before = client.get(SNAPSHOT_URL).json()
    event_id = before["recent_events"][0]["event_id"]
    client.post(f"/api/v1/events/{event_id}/review",
                json={"schema_version": "1.0", "action": "DISMISS", "note": "허용 장비"})
    # 세션이 바뀐 뒤에도 이전 세션의 이벤트를 연결한다.
    client.put("/internal/v1/session", json={"session": {**SESSION, "session_id": "next"}})

    linked = client.get(f"{API}/events/{event_id}/windows").json()
    assert [w["record"] for w in linked["windows"]] == rows[1:4]
    wide = client.get(f"{API}/events/{event_id}/windows", params={"margin_seconds": 1}).json()
    assert len(wide["windows"]) == 5
    assert client.get(f"{API}/events/none/windows").status_code == 404
    assert client.post(f"{API}/candidates/sync").json() == {"candidates": 1, "withdrawn": 0}
    [label] = client.get(f"{API}/labels", params={"status": "CANDIDATE"}).json()["labels"]
    assert label["event"]["review_note"] == "허용 장비"
    assert label["window_count"] == 3
    decided = client.post(f"{API}/labels/{label['label_id']}/decision", json={
        "status": "VERIFIED", "label": "NORMAL", "verified_by": "검토자"})
    assert decided.json()["label"] == "NORMAL"
    assert client.get(f"{API}/stats").json()["by_ground_truth"] == {"NORMAL": 3, "UNKNOWN": 2}


def test_training_api_requires_token(tmp_path):
    with serve(settings(tmp_path, ingest_token="secret")) as c:
        assert c.get(f"{API}/stats").status_code == 401
        assert c.post(f"{API}/windows", json=window()).status_code == 401
        assert c.get(f"{API}/stats", headers={"Authorization": "Bearer secret"}).status_code == 200


# --- 장애 격리 ---


def assert_operational(client, second):
    response = client.post("/internal/v1/predictions", json={
        "timestamp": iso(time.time() + second / 100), "sensor_id": "sensor-01",
        "band_name": "wifi-2g", "anomaly_score": 0.9, "state": "ALERT"})
    assert response.json()["applied"] == 1
    snap = check(SNAPSHOT, client.get(SNAPSHOT_URL).json(), "snapshot")
    assert snap["system"]["overall_state"] == "ALERT"


def test_broken_training_db_does_not_affect_operations(tmp_path):
    config = settings(tmp_path)
    broken = Path(config.training_db_path)
    broken.write_bytes(b"not a database" * 100)
    with serve(config) as client:
        for path in ("/windows", "/stats", "/health"):
            response = client.get(f"{API}{path}")
            assert response.status_code == 503
            assert response.json()["error"]["code"] == "TRAINING_UNAVAILABLE"
        assert client.post(f"{API}/windows", json=window()).status_code == 503
        assert_operational(client, 1)
        assert broken.read_bytes().startswith(b"not a database")
        # 파일을 치우면 서버를 재시작하지 않아도 복구된다.
        broken.unlink()
        assert client.post(f"{API}/windows", json=window()).json() == {"result": "accepted"}


def test_locked_or_full_training_db_does_not_block_operations(tmp_path):
    config = settings(tmp_path)
    with serve(config) as client:
        client.post(f"{API}/windows", json=window())
        locker = sqlite3.connect(config.training_db_path, isolation_level=None)
        locker.execute("BEGIN IMMEDIATE")
        results = []

        def blocked():
            import httpx
            results.append(httpx.post(f"{client.base_url}{API}/windows", json=window(1),
                                      timeout=20).status_code)

        thread = threading.Thread(target=blocked)
        thread.start()
        time.sleep(0.2)
        started = time.monotonic()
        assert_operational(client, 1)
        assert client.get(f"{API}/stats").status_code == 200
        assert time.monotonic() - started < 2
        assert thread.is_alive()
        thread.join()
        locker.close()
        assert results == [503]
        assert client.post(f"{API}/windows", json=window(1)).json() == {"result": "accepted"}
    full = settings(tmp_path, training_min_free_mb=10**9)
    with serve(full) as client:
        response = client.post(f"{API}/windows", json=window(2))
        assert response.json()["error"]["code"] == "TRAINING_STORAGE_FULL"
        assert client.get(f"{API}/stats").json()["window_count"] == 2
        assert_operational(client, 2)


def test_operations_stay_responsive_during_bulk_ingest(client):
    rows = [window(i, sensor=f"s{i % 4}") for i in range(5000)]
    body, results = json.dumps(rows), []

    def bulk():
        import httpx
        results.append(httpx.post(f"{client.base_url}{API}/windows", content=body,
                                  timeout=30).json()["accepted"])

    thread = threading.Thread(target=bulk)
    thread.start()
    slowest = 0.0
    while thread.is_alive():
        started = time.monotonic()
        client.get(SNAPSHOT_URL)
        slowest = max(slowest, time.monotonic() - started)
    assert results == [5000]
    assert slowest < 1


def test_paths_are_separate(tmp_path, monkeypatch):
    same = str(tmp_path / "same.sqlite3")
    with pytest.raises(ValueError):
        Settings(db_path=same, training_db_path=f"{tmp_path}/x/../same.sqlite3")
    monkeypatch.setenv("RF_TRAINING_DB_PATH", same)
    assert Settings.from_env().training_db_path == same
    assert Settings.from_env(demo=True).training_db_path == ":memory:"
    monkeypatch.delenv("RF_TRAINING_DB_PATH")
    assert Settings.from_env().training_db_path.endswith("backend/data/rf_training.sqlite3")


def test_training_never_opens_operational_db(tmp_path):
    config = settings(tmp_path)
    with serve(config) as client:
        assert_operational(client, 1)
    with pytest.raises(sqlite3.DatabaseError, match="not an RF training database"):
        open_db(config.db_path)
    with pytest.raises(sqlite3.DatabaseError):
        restore(config.training_db_path, config.db_path)


# --- 백업과 복구 ---


def test_backup_and_restore_while_store_is_open(store, path, tmp_path):
    store.ingest([window(0)])
    saved = backup(path, str(tmp_path / "saved.sqlite3"))
    with pytest.raises(FileExistsError):
        backup(path, saved)
    store.ingest([window(1)])
    kept = restore(path, saved)
    assert store.stats({})["window_count"] == 1  # 열려 있던 연결도 새 파일을 사용한다.
    verify(kept)
    old = TrainingStore(kept)
    assert old.stats({})["window_count"] == 2
    old.close()

    Path(tmp_path / "bad.sqlite3").write_bytes(b"x" * 5000)
    with pytest.raises(sqlite3.DatabaseError):
        restore(path, str(tmp_path / "bad.sqlite3"))
    assert store.stats({})["window_count"] == 1


def test_admin_commands(path, tmp_path, monkeypatch, capsys):
    monkeypatch.setenv("RF_TRAINING_DB_PATH", path)
    source, target = tmp_path / "in.jsonl", tmp_path / "out.jsonl"
    source.write_text("\n".join(json.dumps(window(i)) for i in range(3)) + "\n\nbad\n")
    run = training_admin.main
    assert run(["init"]) == 0
    assert run(["import", str(source)]) == 1
    assert f"{source}:5:" in capsys.readouterr().out
    store = TrainingStore(path)
    store.create_dataset({"name": "d"})
    store.close()
    assert run(["export", "d", "1", str(target)]) == 0
    assert target.read_text() == "\n".join(
        json.dumps(window(i), separators=(",", ":")) for i in range(3)) + "\n"
    assert run(["backup", str(tmp_path / "b.sqlite3")]) == 0
    assert run(["reset"]) == 0
    assert TrainingStore(path).stats({})["window_count"] == 0
    assert run(["restore", str(tmp_path / "b.sqlite3")]) == 0
    assert TrainingStore(path).stats({})["window_count"] == 3
    assert run(["check"]) == 0
    with pytest.raises(SystemExit, match="does not exist"):
        run(["restore", str(tmp_path / "none")])


def test_online_backup_api(client, tmp_path):
    client.post(f"{API}/windows", json=window())
    response = client.post(f"{API}/backup")
    assert response.status_code == 201
    verify(str(tmp_path / "backups" / response.json()["file"]))


def test_feature_list_matches_contract():
    schema = json.loads((REPO_ROOT / "contracts/model.feature-window.schema.json").read_text())
    assert list(FEATURES) == schema["properties"]["features"]["required"]
