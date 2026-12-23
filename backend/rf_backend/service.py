"""상태 저장과 메시지 발행.

모든 변경은 SQLite 트랜잭션 하나에서 저장하고, 같은 트랜잭션에서 SSE 메시지를 기록한다.
따라서 서버가 재시작되어도 snapshot과 Last-Event-ID 재전송이 서로 어긋나지 않는다.
이벤트 루프 하나에서만 호출하므로 별도의 잠금은 사용하지 않는다.
"""

from __future__ import annotations

import asyncio
import json
import re
import secrets
import sqlite3
import time
from collections.abc import Callable, Iterable, Iterator
from contextlib import contextmanager
from pathlib import Path
from typing import Any

from .auth import AuthStore
from .config import Settings
from .contract import (
    REVIEW_REQUEST,
    SCHEMA_VERSION,
    SNAPSHOT,
    STATES,
    ApiError,
    bad_request,
    check,
    check_message,
    iso,
    normalize_time,
    parse_time,
)
from .location import LocationStore
from .predictions import FEATURE_LABELS, Prediction
from .rooms import RoomStore

MAX_FUTURE_S = 60
REVIEW_STATUS = {"ACKNOWLEDGE": "ACKNOWLEDGED", "DISMISS": "DISMISSED", "RESET": "UNREVIEWED"}

SCHEMA = """
CREATE TABLE IF NOT EXISTS meta (key TEXT PRIMARY KEY, value TEXT NOT NULL);
CREATE TABLE IF NOT EXISTS sensors (
  session TEXT, sensor_id TEXT, doc TEXT NOT NULL,
  received REAL, sent REAL NOT NULL DEFAULT 0, PRIMARY KEY (session, sensor_id));
CREATE TABLE IF NOT EXISTS bands (
  session TEXT, sensor_id TEXT, band_name TEXT, doc TEXT NOT NULL,
  PRIMARY KEY (session, sensor_id, band_name));
CREATE TABLE IF NOT EXISTS scores (
  session TEXT, sensor_id TEXT, band_name TEXT, timestamp TEXT, doc TEXT NOT NULL,
  PRIMARY KEY (session, sensor_id, band_name, timestamp));
CREATE TABLE IF NOT EXISTS events (
  event_id TEXT PRIMARY KEY, session TEXT NOT NULL, status TEXT NOT NULL,
  ended_at TEXT, channel TEXT, doc TEXT NOT NULL);
CREATE INDEX IF NOT EXISTS events_by_status ON events (session, status, ended_at);
CREATE TABLE IF NOT EXISTS reviews (
  id INTEGER PRIMARY KEY, idempotency_key TEXT UNIQUE, event_id TEXT NOT NULL,
  request TEXT NOT NULL, response TEXT NOT NULL, created_at TEXT NOT NULL);
CREATE TABLE IF NOT EXISTS received (
  id INTEGER PRIMARY KEY, session TEXT, message_id TEXT, UNIQUE (session, message_id));
CREATE TABLE IF NOT EXISTS log (
  seq INTEGER PRIMARY KEY AUTOINCREMENT, type TEXT NOT NULL, doc TEXT NOT NULL);
"""


def dumps(value: Any) -> str:
    return json.dumps(value, ensure_ascii=False, separators=(",", ":"), allow_nan=False)


class Service:
    def __init__(self, settings: Settings, clock: Callable[[], float] = time.time) -> None:
        self.settings = settings
        self.clock = clock
        if settings.db_path != ":memory:":
            Path(settings.db_path).parent.mkdir(parents=True, exist_ok=True)
        self.db = sqlite3.connect(settings.db_path, isolation_level=None, check_same_thread=False)
        self.db.row_factory = sqlite3.Row
        self.db.execute("PRAGMA journal_mode=WAL")
        self.db.execute("PRAGMA synchronous=NORMAL")
        self.db.executescript(SCHEMA)
        if self._get("epoch") is None:
            self._set("epoch", secrets.token_hex(4))
        self.epoch: str = self._get("epoch")
        self._last_now: float = self._get("last_now") or 0.0
        self._log_start: int = self._get("log_start") or 0
        # 스트림별로 신호를 나눠야 위치 메시지가 대시보드의 heartbeat를 늦추지 않는다.
        self._signals = {"dashboard": asyncio.Event(), "location": asyncio.Event()}
        self._pending: set[str] = set()
        self._drop_streams = False
        # 값이 바뀌면 열려 있는 스트림이 종료되고, 클라이언트는 snapshot부터 다시 받는다.
        self.generation = 0
        self.location = LocationStore(self)
        self.rooms = RoomStore(self)
        self.auth = AuthStore(self)

    def close(self) -> None:
        self.db.close()

    # --- 저장소 기본 동작 -------------------------------------------------

    def _get(self, key: str) -> Any:
        row = self.db.execute("SELECT value FROM meta WHERE key = ?", (key,)).fetchone()
        return None if row is None else json.loads(row[0])

    def _set(self, key: str, value: Any) -> None:
        self.db.execute("INSERT OR REPLACE INTO meta VALUES (?, ?)", (key, dumps(value)))

    @contextmanager
    def transaction(self) -> Iterator[None]:
        self._pending, self._drop_streams = set(), False
        self.db.execute("BEGIN IMMEDIATE")
        try:
            yield
            self._set("last_now", self._last_now)
            self.db.execute("COMMIT")
        except BaseException:
            self.db.execute("ROLLBACK")
            self._log_start = self._get("log_start") or 0
            raise
        if self._drop_streams:
            self.end_streams()
        else:
            self._wake(self._pending)

    def mark_changed(self, name: str) -> None:
        """현재 트랜잭션이 저장되면 해당 스트림을 깨운다."""
        self._pending.add(name)

    def _wake(self, names: Iterable[str]) -> None:
        for name in names:
            waiting, self._signals[name] = self._signals[name], asyncio.Event()
            waiting.set()

    def now(self) -> float:
        """시스템 시계가 뒤로 가도 발행 시각은 감소하지 않는다."""
        self._last_now = max(self._last_now, self.clock())
        return self._last_now

    def envelope(self, kind: str, payload: dict[str, Any], message_id: str) -> dict[str, Any]:
        return {
            "schema_version": SCHEMA_VERSION,
            "message_id": message_id,
            "type": kind,
            "emitted_at": iso(self.now()),
            "payload": payload,
        }

    def message_id(self, seq: int) -> str:
        return f"msg-{self.epoch}-{seq:08d}"

    def _set_log_start(self, value: int) -> None:
        self._log_start = value
        self._set("log_start", value)

    def _publish(self, kind: str, payload: dict[str, Any]) -> None:
        seq = self.log_end() + 1
        message = check_message(self.envelope(kind, payload, self.message_id(seq)))
        self.db.execute(
            "INSERT INTO log (seq, type, doc) VALUES (?, ?, ?)",
            (seq, kind, dumps(message)),
        )
        oldest = seq - self.settings.log_messages
        if oldest > self._log_start:
            self.db.execute("DELETE FROM log WHERE seq <= ?", (oldest,))
            self._set_log_start(oldest)
        self.mark_changed("dashboard")

    # --- 스트림 -----------------------------------------------------------

    def log_start(self) -> int:
        """재전송할 수 없는 마지막 메시지 번호."""
        return self._log_start

    def log_end(self) -> int:
        return self.db.execute("SELECT MAX(seq) FROM log").fetchone()[0] or self.log_start()

    def resume_from(self, last_event_id: str | None) -> tuple[int, bool]:
        """(이어서 보낼 위치, 공백 여부)를 반환한다."""
        end = self.log_end()
        if not last_event_id:
            return end, False
        match = re.fullmatch(rf"msg-{self.epoch}-(\d{{1,18}})", last_event_id)
        if match and self.log_start() <= int(match[1]) <= end:
            return int(match[1]), False
        return end, True

    def messages_after(self, seq: int, limit: int = 200) -> list[tuple[int, str, str]]:
        rows = self.db.execute(
            "SELECT seq, type, doc FROM log WHERE seq > ? ORDER BY seq LIMIT ?", (seq, limit)
        )
        return [tuple(row) for row in rows]

    def change_signal(self, name: str = "dashboard") -> asyncio.Event:
        return self._signals[name]

    def end_streams(self) -> None:
        """열려 있는 스트림을 정상 종료시켜 클라이언트가 바로 재연결하게 한다."""
        self.generation += 1
        self._wake(list(self._signals))

    # --- 세션 -------------------------------------------------------------

    @property
    def session_id(self) -> str:
        session = self._get("session")
        return session["session_id"] if session else ""

    @property
    def finished(self) -> bool:
        session = self._get("session")
        return session is not None and session["status"] == "FINISHED"

    def _active_bands(self) -> set[str]:
        rows = self.db.execute(
            "SELECT DISTINCT json_extract(doc, '$.band_name') FROM events "
            "WHERE session = ? AND status = 'ACTIVE'", (self.session_id,))
        return {row[0] for row in rows}

    def _bands(self, sensor_id: str | None = None) -> list[dict[str, Any]]:
        """현재 대역 상태. 저장된 A의 마지막 상태는 바꾸지 않는다.

        세션이 끝나면 새 관측이 없어 마지막 상태가 계속 남는다. 따라서 진행 중인 이벤트가
        있는 대역만 상태를 유지하고 나머지는 NORMAL로 보여 준다.
        """
        rows = self.db.execute(
            "SELECT doc FROM bands WHERE session = :s AND (:id IS NULL OR sensor_id = :id) "
            "ORDER BY sensor_id, band_name", {"s": self.session_id, "id": sensor_id})
        bands = [json.loads(row[0]) for row in rows]
        if self.finished:
            active = self._active_bands()
            for band in bands:
                if band["band_name"] not in active:
                    band["state"] = "NORMAL"
        return bands

    def set_session(self, session: dict[str, Any], sensors: Iterable[dict[str, Any]] = ()) -> None:
        """세션과 센서 배치를 등록한다. 이전 세션의 기록은 DB에 남는다."""
        sensors = list(sensors)
        if session == self._get("session") and all(
            (known := self._sensor(s["sensor_id"])) and {**known, **s} == known for s in sensors
        ):
            return  # 재전송된 같은 요청으로 스트림을 끊지 않는다.
        with self.transaction():
            changed = session["session_id"] != self.session_id
            self._set("session", session)
            if changed:
                self._set_log_start(self.log_end())
                self.db.execute("DELETE FROM log")
            for s in sensors:
                current = self._sensor(s["sensor_id"])
                base = current or self._blank_sensor(s["sensor_id"])
                self._save_sensor({**base, **s})
            self._refresh_system(self.now(), force=True)
            # 세션과 센서 배치를 전달하는 스트림 메시지가 계약에 없다.
            self._drop_streams = True

    # --- 센서와 시스템 상태 -----------------------------------------------

    @staticmethod
    def _blank_sensor(sensor_id: str) -> dict[str, Any]:
        return {
            "sensor_id": sensor_id,
            "display_name": sensor_id,
            "location": None,
            "status": "OFFLINE",
            "last_seen_at": None,
        }

    def _sensor(self, sensor_id: str) -> dict[str, Any] | None:
        row = self.db.execute(
            "SELECT doc FROM sensors WHERE session = ? AND sensor_id = ?",
            (self.session_id, sensor_id),
        ).fetchone()
        return None if row is None else json.loads(row[0])

    def _save_sensor(self, sensor: dict[str, Any]) -> None:
        self.db.execute(
            "INSERT INTO sensors (session, sensor_id, doc) VALUES (?, ?, ?) "
            "ON CONFLICT DO UPDATE SET doc = excluded.doc",
            (self.session_id, sensor["sensor_id"], dumps(sensor)),
        )

    def _set_sensor_status(
        self, sensor_id: str, status: str, *, error: str | None = None, seen: float | None = None
    ) -> None:
        now = self.now()
        key = (self.session_id, sensor_id)
        row = self.db.execute(
            "SELECT doc, sent FROM sensors WHERE session = ? AND sensor_id = ?", key
        ).fetchone()
        if row is None:
            sensor = self._blank_sensor(sensor_id)
            sent = 0.0
            self._drop_streams = True
        else:
            sensor = json.loads(row[0])
            sent = row[1]
        changed = sensor["status"] != status or error is not None
        sensor["status"] = status
        if seen is not None:
            sensor["last_seen_at"] = iso(seen)
        should_publish = changed or now - sent >= self.settings.status_refresh_s
        next_sent = now if should_publish else sent
        self.db.execute(
            "INSERT INTO sensors (session, sensor_id, doc, received, sent) VALUES (?, ?, ?, ?, ?) "
            "ON CONFLICT DO UPDATE SET doc = excluded.doc, "
            "received = COALESCE(excluded.received, sensors.received), sent = excluded.sent",
            (*key, dumps(sensor), seen, next_sent),
        )
        if should_publish:
            self._publish("sensor_status", {
                "sensor_id": sensor_id,
                "status": status,
                "last_seen_at": sensor["last_seen_at"],
                "error_message": error,
            })

    def _model(self) -> dict[str, Any]:
        return self._get("model") or {
            "status": "OFFLINE", "version": None, "last_inference_at": None,
        }

    def _update_model(self, *, inferred_at: str | None = None, **changes: Any) -> None:
        model = self._model()
        version = changes.get("version")
        if version and version != model["version"]:
            # 모델 버전을 전달하는 스트림 메시지가 계약에 없으므로 snapshot을 다시 받게 한다.
            self._drop_streams = True
        model.update({k: v for k, v in changes.items() if v is not None})
        if inferred_at:
            model["last_inference_at"] = max(model["last_inference_at"] or "", inferred_at)
        self._set("model", model)

    def _compute_system_from(
        self,
        sensors: list[dict[str, Any]],
        active_events: list[dict[str, Any]],
        bands: list[dict[str, Any]],
    ) -> tuple[str, str]:
        online = sum(s["status"] == "ONLINE" for s in sensors)
        ready = self._model()["status"] == "READY"
        if ready and sensors and online == len(sensors):
            status = "RUNNING"
        else:
            status = "DEGRADED" if ready or online else "OFFLINE"
        # A가 정한 상태 중 가장 높은 값을 고를 뿐, 점수로 상태를 다시 계산하지 않는다.
        states = [e["state"] for e in active_events] + [b["state"] for b in bands]
        return status, max(states, key=STATES.index, default="NORMAL")

    def _compute_system(self) -> tuple[str, str]:
        sensors = [json.loads(r[0]) for r in self.db.execute(
            "SELECT doc FROM sensors WHERE session = ?", (self.session_id,))]
        active = [json.loads(r[0]) for r in self.db.execute(
            "SELECT doc FROM events WHERE session = ? AND status = 'ACTIVE'", (self.session_id,))]
        return self._compute_system_from(sensors, active, self._bands())

    def _refresh_system(self, now: float, *, force: bool = False) -> None:
        status, overall = self._compute_system()
        current = [status, overall, self._model()["status"]]
        sent = self._get("system_sent")
        due = force or sent is None or now - sent["at"] >= self.settings.status_refresh_s
        if (sent and sent["value"] == current) and not due:
            return
        self._set("system_sent", {"value": current, "at": now})
        self._publish("system_status", {
            "status": status,
            "overall_state": overall,
            "model_status": current[2],
            "last_update_at": iso(now),
        })

    def tick(self) -> None:
        """수신이 멈춘 센서, 모델, 위치 엔진을 찾아 상태를 바꾼다."""
        self.location.tick()
        now, cfg = self.now(), self.settings
        overdue: list[tuple[str, str]] = []
        for row in self.db.execute(
            "SELECT doc, received FROM sensors WHERE session = ? AND received IS NOT NULL",
            (self.session_id,),
        ):
            sensor, silent = json.loads(row["doc"]), now - row["received"]
            if silent >= cfg.sensor_offline_s and sensor["status"] in ("ONLINE", "STALE"):
                overdue.append((sensor["sensor_id"], "OFFLINE"))
            elif silent >= cfg.sensor_stale_s and sensor["status"] == "ONLINE":
                overdue.append((sensor["sensor_id"], "STALE"))
        received = self._get("model_received") or 0.0
        model_lost = (
            self._model()["status"] in ("READY", "WARMING")
            and now - received >= cfg.model_offline_s
        )
        if not overdue and not model_lost:
            return
        with self.transaction():
            for sensor_id, status in overdue:
                self._set_sensor_status(sensor_id, status)
            if model_lost:
                self._update_model(status="OFFLINE")
            self._refresh_system(now)

    # --- 점수 -------------------------------------------------------------

    def ingest_predictions(self, predictions: list[Prediction]) -> dict[str, int]:
        self.reject_future(p.timestamp for p in predictions)
        result = {"applied": 0, "duplicate": 0, "late": 0}
        with self.transaction():
            for p in sorted(predictions, key=lambda item: item.timestamp):
                result[self._apply_prediction(p, record_received=False)] += 1
            if predictions:
                now = self.now()
                self._set("model_received", now)
                self._refresh_system(now)
        return result

    def reject_future(self, timestamps: Iterable[str]) -> None:
        # 미래 시각을 받아들이면 이후의 정상 데이터가 모두 늦은 데이터로 처리된다.
        limit = iso(self.now() + MAX_FUTURE_S)
        for value in timestamps:
            if value > limit:
                raise bad_request(f"timestamp {value} is in the future; check the sensor clock")

    def _apply_prediction(self, p: Prediction, *, record_received: bool = True) -> str:
        now, key = self.now(), (self.session_id, p.sensor_id, p.band_name)
        if record_received:
            self._set("model_received", now)
        self._set_sensor_status(p.sensor_id, "ONLINE", seen=now)

        row = self.db.execute(
            "SELECT doc FROM bands WHERE session = ? AND sensor_id = ? AND band_name = ?", key
        ).fetchone()
        current = json.loads(row[0])["updated_at"] if row else None
        late = current is not None and p.timestamp < current
        inserted = self.db.execute(
            "INSERT OR IGNORE INTO scores VALUES (?, ?, ?, ?, ?)",
            (*key, p.timestamp, dumps(p.point)),
        ).rowcount
        if not inserted:
            self._update_model(status="READY", inferred_at=p.timestamp)
            return "duplicate"
        self.db.execute(
            "DELETE FROM scores WHERE session = ? AND sensor_id = ? AND band_name = ? "
            "AND timestamp <= (SELECT timestamp FROM scores WHERE session = ? AND sensor_id = ? "
            "AND band_name = ? ORDER BY timestamp DESC LIMIT 1 OFFSET ?)",
            (*key, *key, self.settings.history_points),
        )
        # 늦은 점수도 전달한다. 클라이언트는 timestamp를 비교해 시계열에만 넣는다.
        if self.finished and p.band_name not in self._active_bands():
            # 종료 후 도착한 점수는 이력에만 남긴다. 그대로 알리면 경고가 다시 표시된다.
            self._drop_streams = True
        else:
            self._publish("score_update", p.point)
        if late:
            self._update_model(status="READY", inferred_at=p.timestamp)
            return "late"
        # 재전송되거나 늦은 점수가 모델 버전을 이전 값으로 되돌리지 않게 한다.
        self._update_model(status="READY", inferred_at=p.timestamp, version=p.model_version)
        band = {
            "band_name": p.band_name, "anomaly_score": p.anomaly_score,
            "state": p.state, "updated_at": p.timestamp,
        }
        self.db.execute("INSERT OR REPLACE INTO bands VALUES (?, ?, ?, ?)", (*key, dumps(band)))
        if self.settings.event_source == "derive":
            self._derive_event(p)
        return "applied"

    # --- 이벤트 -----------------------------------------------------------

    def _derive_event(self, p: Prediction) -> None:
        """A의 상태가 NORMAL을 벗어난 연속 구간을 이벤트 하나로 기록한다."""
        channel = dumps([p.sensor_id, p.band_name])
        row = self.db.execute(
            "SELECT doc FROM events WHERE session = ? AND status = 'ACTIVE' AND channel = ?",
            (self.session_id, channel),
        ).fetchone()
        active = json.loads(row[0]) if row else None
        # 이벤트 점수는 null이 될 수 없으므로 측정값이 없으면 직전 점수를 유지한다.
        score = p.anomaly_score
        if score is None:
            score = active["anomaly_score"] if active else None
        closing = p.state == "NORMAL"
        if score is None or (active is None and (closing or self.finished)):
            return
        started = active["started_at"] if active else p.timestamp
        seconds = round(parse_time(p.timestamp) - parse_time(started), 3)
        sensor = self._sensor(p.sensor_id)
        if active is None:
            stamp = re.sub(r"\D", "", started)
            event_id = f"evt-{stamp}-{secrets.token_hex(3)}"
        else:
            event_id = active["event_id"]
        labels = [FEATURE_LABELS.get(f, f) for f in p.features]
        if closing:
            explanation = f"관측 상태가 정상으로 돌아와 {seconds:g}초 만에 이벤트가 종료됨"
        else:
            explanation = f"{p.band_name} 대역에서 평소와 다른 신호가 관측됨"
            if labels:
                explanation += f" (주요 특징: {', '.join(labels)})"
        reasons = [f"FEATURE_{f.upper()}" for f in p.features]
        self._save_event({
            "event_id": event_id,
            "status": "RESOLVED" if closing else "ACTIVE",
            "state": active["state"] if closing else p.state,
            "review_status": "UNREVIEWED",
            "started_at": started,
            "updated_at": p.timestamp,
            "ended_at": p.timestamp if closing else None,
            "duration_seconds": max(0, seconds),
            "anomaly_score": score,
            "band_name": p.band_name,
            "sensor_ids": [p.sensor_id],
            "location_hint": sensor["location"] if sensor else None,
            "reason_codes": active["reason_codes"] if closing else reasons,
            "explanation": explanation,
            # A의 출력에는 특징의 측정값과 기준값이 없으므로 지어내지 않고 비워 둔다.
            "evidence": [],
        }, channel)

    def event_row(self, event_id: str) -> sqlite3.Row | None:
        return self.db.execute("SELECT * FROM events WHERE event_id = ?", (event_id,)).fetchone()

    def stored_event(self, event_id: str) -> tuple[str, dict[str, Any]] | None:
        """이전 세션까지 포함해 (세션 ID, 이벤트)를 찾는다."""
        row = self.event_row(event_id)
        return None if row is None else (row["session"], json.loads(row["doc"]))

    def reviewed_events(self) -> list[dict[str, Any]]:
        """리뷰한 적이 있는 모든 이벤트와 마지막 리뷰. 학습용 DB로 복사할 때 읽기만 한다."""
        rows = self.db.execute(
            "SELECT e.session, e.doc, r.response FROM reviews r JOIN events e USING (event_id) "
            "WHERE r.id IN (SELECT MAX(id) FROM reviews GROUP BY event_id) ORDER BY r.id")
        return [{
            "session_id": row["session"], "event": json.loads(row["doc"]),
            **{k: json.loads(row["response"])[k] for k in ("reviewed_at", "note")},
        } for row in rows]

    def _save_event(self, event: dict[str, Any], channel: str | None = None) -> str:
        event = dict(event)
        for field in ("started_at", "updated_at", "ended_at"):
            event[field] = normalize_time(event[field], field)
        row = self.event_row(event["event_id"])
        resolved = event["status"] == "RESOLVED"
        # 리뷰 상태는 이 서버가 관리하므로 모델이 보낸 값을 사용하지 않는다.
        event["review_status"] = "UNREVIEWED"
        if row is not None:
            if row["session"] != self.session_id:
                raise ApiError(409, "EVENT_CONFLICT", "event_id belongs to another session")
            current = json.loads(row["doc"])
            event["review_status"] = current["review_status"]
            older = event["updated_at"] < current["updated_at"]
            if current["status"] == "RESOLVED" and (not resolved or older):
                return "ignored"
            if older and not resolved:
                return "ignored"
            # 종료 통지는 늦게 도착해도 반영한다. 버리면 이벤트가 계속 활성으로 남는다.
            event["updated_at"] = max(event["updated_at"], current["updated_at"])
        if resolved and event["ended_at"] is None:
            event["ended_at"] = event["updated_at"]
        self._store_event(event, channel)
        self._publish("event_closed" if resolved else "event_upsert", event)
        if resolved and self.finished:
            # 대역 상태도 함께 바뀌지만 전달할 메시지가 없으므로 snapshot을 다시 받게 한다.
            self._drop_streams = True
        return "applied"

    def _store_event(self, event: dict[str, Any], channel: str | None = None) -> None:
        self.db.execute(
            "INSERT INTO events VALUES (?, ?, ?, ?, ?, ?) ON CONFLICT (event_id) DO UPDATE SET "
            "status = excluded.status, ended_at = excluded.ended_at, doc = excluded.doc",
            (event["event_id"], self.session_id, event["status"], event["ended_at"], channel,
             dumps(event)),
        )

    # --- A가 보내는 계약 메시지 -------------------------------------------

    def ingest_message(self, raw: Any) -> str:
        message = check_message(raw)
        kind, payload = message["type"], message["payload"]
        if kind in ("event_upsert", "event_closed"):
            if self.settings.event_source != "model":
                raise ApiError(
                    409, "EVENT_SOURCE_MISMATCH", "set RF_EVENT_SOURCE=model to send events"
                )
            self.reject_future([normalize_time(payload["updated_at"], "updated_at")])
        prediction = None
        if kind == "score_update":
            prediction = Prediction(**{
                **payload, "timestamp": normalize_time(payload["timestamp"], "timestamp"),
            })
            self.reject_future([prediction.timestamp])

        with self.transaction():
            if not self.db.execute(
                "INSERT OR IGNORE INTO received (session, message_id) VALUES (?, ?)",
                (self.session_id, message["message_id"]),
            ).rowcount:
                return "duplicate"
            self.db.execute(
                "DELETE FROM received WHERE id <= (SELECT MAX(id) FROM received) - ?",
                (self.settings.log_messages,),
            )
            now, result = self.now(), "applied"
            if prediction:
                result = self._apply_prediction(prediction)
            elif kind in ("event_upsert", "event_closed"):
                result = self._save_event(payload)
            elif kind == "sensor_status":
                alive = payload["status"] == "ONLINE"
                self._set_sensor_status(
                    payload["sensor_id"], payload["status"],
                    error=payload["error_message"], seen=now if alive else None,
                )
            elif kind == "system_status":
                # status와 overall_state는 이 서버가 센서와 이벤트를 모아 계산한다.
                self._update_model(status=payload["model_status"])
            elif kind == "error":
                self._publish("error", payload)
            if kind != "sensor_status":
                self._set("model_received", now)
            self._refresh_system(now)
        return result

    # --- 리뷰 -------------------------------------------------------------

    def review(
        self,
        event_id: str,
        body: Any,
        key: str | None,
        *,
        reviewed_by: str | None = None,
    ) -> dict[str, Any]:
        check(REVIEW_REQUEST, body, "review")
        request = dumps([body["action"], body["note"]])
        if key:
            row = self.db.execute(
                "SELECT * FROM reviews WHERE idempotency_key = ?", (key,)
            ).fetchone()
            if row:
                if row["event_id"] != event_id or row["request"] != request:
                    raise ApiError(
                        409, "REVIEW_CONFLICT", "Idempotency-Key was used for another request"
                    )
                return json.loads(row["response"])
        row = self.event_row(event_id)
        if row is None or row["session"] != self.session_id:
            raise ApiError(404, "EVENT_NOT_FOUND", "Requested event does not exist")

        with self.transaction():
            reset = body["action"] == "RESET"
            now = iso(self.now())
            response = {
                "schema_version": SCHEMA_VERSION,
                "event_id": event_id,
                "review_status": REVIEW_STATUS[body["action"]],
                "reviewed_at": None if reset else now,
                "reviewed_by": None if reset else reviewed_by,
                "note": body["note"],
            }
            self.db.execute(
                "INSERT INTO reviews (idempotency_key, event_id, request, response, created_at) "
                "VALUES (?, ?, ?, ?, ?)",
                (key or None, event_id, request, dumps(response), now),
            )
            event = {**json.loads(row["doc"]), "review_status": response["review_status"]}
            self._store_event(event)
            # 다른 화면에도 리뷰 결과를 알린다. RF 필드와 updated_at은 바꾸지 않는다.
            resolved = event["status"] == "RESOLVED"
            self._publish("event_closed" if resolved else "event_upsert", event)
        return response

    # --- snapshot ---------------------------------------------------------

    def snapshot(self) -> dict[str, Any]:
        session = self.session_id

        def docs(query: str, *args: Any) -> list[dict[str, Any]]:
            return [json.loads(row[0]) for row in self.db.execute(query, (session, *args))]

        sensors = docs("SELECT doc FROM sensors WHERE session = ? ORDER BY sensor_id")
        band_rows = self.db.execute(
            "SELECT sensor_id, doc FROM bands WHERE session = ? ORDER BY sensor_id, band_name",
            (session,),
        ).fetchall()
        active = docs("SELECT doc FROM events WHERE session = ? AND status = 'ACTIVE' "
                      "ORDER BY json_extract(doc, '$.started_at') DESC")
        active_bands = {e["band_name"] for e in active} if self.finished else None
        all_bands: list[dict[str, Any]] = []
        bands_by_sensor: dict[str, list[dict[str, Any]]] = {}
        for row in band_rows:
            band = json.loads(row["doc"])
            if active_bands is not None and band["band_name"] not in active_bands:
                band["state"] = "NORMAL"
            all_bands.append(band)
            bands_by_sensor.setdefault(row["sensor_id"], []).append(band)
        for sensor in sensors:
            sensor["bands"] = bands_by_sensor.get(sensor["sensor_id"], [])
        status, overall = self._compute_system_from(sensors, active, all_bands)
        now = self.now()
        sent = self._get("system_sent")
        return check(SNAPSHOT, {
            "schema_version": SCHEMA_VERSION,
            "generated_at": iso(now),
            "system": {
                "status": status, "overall_state": overall,
                "last_update_at": iso(sent["at"] if sent else now),
            },
            "session": self._get("session"),
            "model": self._model(),
            "summary": {
                "online_sensor_count": sum(s["status"] == "ONLINE" for s in sensors),
                "total_sensor_count": len(sensors),
                "active_event_count": len(active),
            },
            "sensors": sensors,
            "score_history": docs("SELECT doc FROM scores WHERE session = ? ORDER BY timestamp"),
            "active_events": active,
            "recent_events": docs(
                "SELECT doc FROM events WHERE session = ? AND status = 'RESOLVED' "
                "ORDER BY ended_at DESC LIMIT ?", self.settings.recent_events),
        }, "snapshot")

    def load_snapshot(self, snap: dict[str, Any]) -> None:
        """기존 상태를 모두 지우고 snapshot으로 채운다. demo 모드에서만 사용한다."""
        if not self.settings.demo:
            raise RuntimeError("load_snapshot is only available in demo mode")
        with self.transaction():
            self._set_log_start(self.log_end())
            for table in ("sensors", "bands", "scores", "events", "reviews", "received", "log",
                          "observations", "estimates"):
                self.db.execute(f"DELETE FROM {table}")
            now, session = self.now(), snap["session"]["session_id"]
            self._set("session", snap["session"])
            self._set("model", snap["model"])
            self._set("model_received", now)
            for sensor in snap["sensors"]:
                self._save_sensor({k: v for k, v in sensor.items() if k != "bands"})
                self.db.executemany("INSERT INTO bands VALUES (?, ?, ?, ?)", [
                    (session, sensor["sensor_id"], b["band_name"], dumps(b))
                    for b in sensor["bands"]])
            self.db.executemany("INSERT INTO scores VALUES (?, ?, ?, ?, ?)", [
                (session, p["sensor_id"], p["band_name"], p["timestamp"], dumps(p))
                for p in snap["score_history"]])
            for event in [*snap["active_events"], *snap["recent_events"]]:
                self._store_event(event)
            self._refresh_system(now, force=True)
            self._drop_streams = True
