from __future__ import annotations

import asyncio
import json
import time
from dataclasses import replace

import pytest
from conftest import EVENT_ID, SESSION, START
from test_api import client, serve  # noqa: F401

from rf_backend import demo
from rf_backend.app import stream
from rf_backend.config import Settings
from rf_backend.contract import LOCATION_ESTIMATE, ApiError, check, iso, load_json
from rf_backend.service import Service

ESTIMATE = load_json("examples/location.estimate.json")
OBSERVATION = load_json("examples/location.observation.json")
STREAM_URL = "/api/v1/location/stream"


@pytest.fixture
def loc(hm, examples):
    """예시의 이벤트가 진행 중인 서버."""
    hm.service.set_session({**SESSION, "session_id": ESTIMATE["session_id"]})
    hm.send(examples["upsert"])
    hm.time = START + 6
    return hm


def estimate(second: float, **extra):
    return {**ESTIMATE, "timestamp": iso(START + second), **extra}


def code(call, *args) -> str:
    with pytest.raises(ApiError) as caught:
        call(*args)
    return caught.value.code


def test_estimate_order_and_track(loc):
    store = loc.service.location
    assert code(store.current, EVENT_ID) == "LOCATION_NOT_FOUND"
    assert store.ingest(estimate(5)) == "applied"
    assert store.ingest(estimate(5)) == "duplicate"
    assert store.ingest(estimate(4)) == "ignored"
    assert code(store.ingest, estimate(6, track_id="other")) == "TRACK_CONFLICT"
    assert store.current(EVENT_ID)["timestamp"] == iso(START + 5)


def test_rejects_invalid_estimates(loc):
    ingest = loc.service.location.ingest
    assert code(ingest, estimate(5, event_id="none")) == "EVENT_NOT_FOUND"
    assert code(ingest, estimate(5, session_id="old")) == "SESSION_MISMATCH"
    for bad in (
        estimate(500),
        estimate(5, position=None),
        estimate(5, status="UNAVAILABLE"),
        estimate(5, status="DEGRADED", tracking_state="LOST"),
    ):
        assert code(ingest, bad) == "INVALID_REQUEST"
    assert loc.service.location.after(0) == []


def test_observations_are_queued_for_the_engine(loc):
    store = loc.service.location
    assert store.observe(OBSERVATION) == "accepted"
    assert store.observe(OBSERVATION) == "duplicate"
    assert code(store.observe, {**OBSERVATION, "band_name": "lte"}) == "INVALID_REQUEST"
    sensor = OBSERVATION["sensors"][0]
    twice = {**OBSERVATION, "sensors": [sensor, {**sensor, "rssi_dbm": -1}]}
    assert code(store.observe, twice) == "INVALID_REQUEST"
    page = store.observations_after(0)
    assert page["observations"] == [OBSERVATION]
    assert store.observations_after(page["next"]) == {"observations": [], "next": page["next"]}


def test_silent_engine_becomes_lost_then_recovers(loc):
    store = loc.service.location
    store.ingest(estimate(6))
    loc.time = START + 10.9
    loc.service.tick()
    assert store.current(EVENT_ID)["tracking_state"] == "TRACKING"
    loc.time = START + 11
    loc.service.tick()
    loc.service.tick()
    lost = check(LOCATION_ESTIMATE, store.current(EVENT_ID), "estimate")
    assert (lost["status"], lost["tracking_state"], lost["position"]) == (
        "UNAVAILABLE", "LOST", None)
    assert lost["track_id"] == ESTIMATE["track_id"]
    assert len(store.after(0)) == 2
    loc.time = START + 12
    assert store.ingest(estimate(12)) == "applied"
    assert store.current(EVENT_ID)["status"] == "FIXED"


def test_final_location_survives_close_and_restart(loc, examples):
    loc.service.location.ingest(estimate(6))
    loc.send(examples["closed"])
    loc.time = START + 60
    loc.service.tick()
    loc.restart()
    assert loc.service.location.current(EVENT_ID)["position"] == ESTIMATE["position"]
    assert loc.service.location.resume_from(None)[1] == []


def test_location_updates_do_not_delay_dashboard_heartbeat(loc):
    loc.service.settings = replace(loc.service.settings, heartbeat_s=0.2)

    async def run() -> int:
        source, beats = stream(loc.service, None), 0

        async def feed() -> None:
            for i in range(20):
                loc.service.location.ingest(estimate(5 + i / 100))
                await asyncio.sleep(0.05)

        task = asyncio.create_task(feed())
        while not task.done():
            beats += "event: heartbeat" in await anext(source)
        await source.aclose()
        return beats

    assert asyncio.run(run()) >= 4


def test_demo_replays_location():
    service = Service(Settings(db_path=":memory:", demo=True, event_source="model"))
    asyncio.run(demo.play(service, speed=1000))
    docs = [json.loads(doc) for _, doc in service.location.after(0)]
    assert [d["status"] for d in docs] == ["FIXED", "UNAVAILABLE"]


def location_events(response):
    fields: dict[str, str] = {}
    for line in response.iter_lines():
        if line.startswith(":"):
            continue
        if line:
            name, value = line.split(": ", 1)
            fields[name] = value
        elif fields:
            assert fields["event"] == "location_estimate"
            yield fields["id"], check(LOCATION_ESTIMATE, json.loads(fields["data"]), "estimate")
            fields = {}


def test_http_flow(client):  # noqa: F811
    client.put("/internal/v1/session", json={"session": SESSION})
    now = time.time()
    client.post("/internal/v1/predictions", json={
        "timestamp": iso(now), "sensor_id": "sensor-01", "band_name": "wifi-2g",
        "anomaly_score": 0.99, "state": "ALERT"})
    event = client.get("/api/v1/dashboard/snapshot").json()["active_events"][0]["event_id"]
    ids = {"event_id": event, "session_id": SESSION["session_id"]}

    def post(offset: float) -> None:
        body = {**ESTIMATE, **ids, "timestamp": iso(now + offset)}
        response = client.post("/internal/v1/location/estimates", json=body)
        assert response.json() == {"result": "applied"}

    url = f"/api/v1/events/{event}/location"
    assert client.get(url).json()["error"]["code"] == "LOCATION_NOT_FOUND"
    observed = {**OBSERVATION, **ids, "timestamp": iso(now)}
    assert client.post("/api/v1/location/observations", json=observed).status_code == 202
    page = client.get("/internal/v1/location/observations").json()
    assert page["observations"] == [observed]
    assert client.get("/internal/v1/location/observations?after=x").status_code == 400
    huge = json.dumps(observed).replace("-55.2", "1e999")
    assert client.post("/api/v1/location/observations", content=huge).status_code == 400

    post(0.01)
    with client.stream("GET", STREAM_URL) as response:
        source = location_events(response)
        first_id, first = next(source)  # 연결하면 현재 위치부터 받는다.
        post(0.02)
        _, second = next(source)
    assert second["timestamp"] > first["timestamp"]
    with client.stream("GET", STREAM_URL, headers={"Last-Event-ID": first_id}) as response:
        assert next(location_events(response))[1] == second
    assert client.get(url).json() == second


def test_location_input_requires_token(tmp_path):
    with serve(Settings(db_path=str(tmp_path / "rf.sqlite3"), ingest_token="secret")) as c:
        assert c.post("/api/v1/location/observations", json=OBSERVATION).status_code == 401
        assert c.post("/internal/v1/location/estimates", json=ESTIMATE).status_code == 401
        assert c.get("/internal/v1/location/observations").status_code == 401
