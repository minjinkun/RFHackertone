from __future__ import annotations

import copy
from dataclasses import replace

import pytest

from rf_backend.config import Settings
from rf_backend.contract import check_message, iso, load_json, parse_time
from rf_backend.predictions import parse_prediction
from rf_backend.service import Service

START = parse_time("2026-12-23T13:20:15.000Z")
EVENT_ID = "evt-20261223-0042"
SESSION = {
    "session_id": "exam-1", "display_name": "A 시험실", "mode": "LIVE",
    "status": "RUNNING", "started_at": "2026-12-23T13:00:00.000Z",
}


class Harness:
    """시간을 직접 움직이고, 발행된 메시지를 계약으로 검사하는 도구."""

    def __init__(self, tmp_path, **settings) -> None:
        self.settings = replace(Settings(db_path=str(tmp_path / "rf.sqlite3")), **settings)
        self.time = START
        self.seq = 0
        self.service = Service(self.settings, clock=lambda: self.time)

    def restart(self) -> None:
        self.service.close()
        self.service = Service(self.settings, clock=lambda: self.time)

    def predict(self, second: float, state: str, score: float | None = 0.99, **extra):
        self.time = START + second
        return self.service.ingest_predictions([parse_prediction({
            "timestamp": iso(self.time), "sensor_id": "sensor-01", "band_name": "wifi-2g",
            "anomaly_score": score, "state": state, "model_version": "m1", **extra,
        })])

    def send(self, message: dict, **payload):
        message = copy.deepcopy(message)
        self.seq += 1
        message["message_id"] = f"a-{self.seq}"
        message["payload"].update(payload)
        self.time = max(self.time, parse_time(message["emitted_at"]))
        return self.service.ingest_message(message)

    def log(self, kind: str | None = None) -> list[dict]:
        import json

        rows = [json.loads(doc) for _, _, doc in self.service.messages_after(0, 100_000)]
        for row in rows:
            check_message(row)
        return [r for r in rows if kind in (None, r["type"])]


@pytest.fixture
def h(tmp_path):
    harness = Harness(tmp_path)
    yield harness
    harness.service.close()


@pytest.fixture
def hm(tmp_path):
    harness = Harness(tmp_path, event_source="model")
    yield harness
    harness.service.close()


@pytest.fixture
def examples():
    names = {"score": "score-update", "upsert": "event-upsert", "closed": "event-closed"}
    return {k: load_json(f"examples/stream.{v}.json") for k, v in names.items()}
