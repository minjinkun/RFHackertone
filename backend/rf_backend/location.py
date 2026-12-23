"""E의 위치추정 입력과 출력을 저장하고 전달한다. 위치는 여기서 계산하지 않는다."""

from __future__ import annotations

import json
import re
from typing import TYPE_CHECKING, Any

from .contract import (
    LOCATION_ESTIMATE,
    LOCATION_OBSERVATION,
    ApiError,
    bad_request,
    check,
    iso,
    normalize_time,
    parse_time,
)

if TYPE_CHECKING:
    from .service import Service

SCHEMA = """
CREATE TABLE IF NOT EXISTS observations (
  seq INTEGER PRIMARY KEY AUTOINCREMENT, session TEXT NOT NULL, event_id TEXT NOT NULL,
  timestamp TEXT NOT NULL, doc TEXT NOT NULL, UNIQUE (event_id, timestamp));
CREATE INDEX IF NOT EXISTS observations_by_session ON observations (session, seq);
CREATE TABLE IF NOT EXISTS estimates (
  seq INTEGER PRIMARY KEY AUTOINCREMENT, session TEXT NOT NULL, event_id TEXT NOT NULL,
  timestamp TEXT NOT NULL, received REAL NOT NULL, doc TEXT NOT NULL,
  UNIQUE (event_id, timestamp));
CREATE INDEX IF NOT EXISTS estimates_by_event ON estimates (event_id, seq);
CREATE INDEX IF NOT EXISTS estimates_by_session ON estimates (session, seq);
"""


class LocationStore:
    def __init__(self, service: Service) -> None:
        self.service = service
        self.db = service.db
        self.db.executescript(SCHEMA)

    # --- 입력 -------------------------------------------------------------

    def _event(self, event_id: str) -> dict[str, Any]:
        row = self.service.event_row(event_id)
        if row is None or row["session"] != self.service.session_id:
            raise ApiError(404, "EVENT_NOT_FOUND", "Requested event does not exist")
        return json.loads(row["doc"])

    def _prepare(self, raw: dict[str, Any]) -> tuple[dict[str, Any], dict[str, Any]]:
        if raw["session_id"] != self.service.session_id:
            raise ApiError(409, "SESSION_MISMATCH", "session_id is not the current session")
        doc = {**raw, "timestamp": normalize_time(raw["timestamp"], "timestamp")}
        self.service.reject_future([doc["timestamp"]])
        return doc, self._event(doc["event_id"])

    def observe(self, raw: Any) -> str:
        """센서 관측을 저장한다. E는 observations_after로 가져간다."""
        doc, event = self._prepare(check(LOCATION_OBSERVATION, raw, "observation"))
        if doc["band_name"] != event["band_name"]:
            raise bad_request("band_name must match the event band")
        ids = [s["sensor_id"] for s in doc["sensors"]]
        if len(ids) != len(set(ids)):
            raise bad_request("each sensor_id may appear only once")
        with self.service.transaction():
            inserted = self.db.execute(
                "INSERT OR IGNORE INTO observations (session, event_id, timestamp, doc) "
                "VALUES (?, ?, ?, ?)",
                (doc["session_id"], doc["event_id"], doc["timestamp"], _dumps(doc)),
            ).rowcount
        return "accepted" if inserted else "duplicate"

    def observations_after(self, seq: int, limit: int = 200) -> dict[str, Any]:
        rows = self.db.execute(
            "SELECT seq, doc FROM observations WHERE session = ? AND seq > ? ORDER BY seq LIMIT ?",
            (self.service.session_id, seq, limit),
        ).fetchall()
        return {
            "observations": [json.loads(row["doc"]) for row in rows],
            "next": rows[-1]["seq"] if rows else seq,
        }

    def ingest(self, raw: Any) -> str:
        """E의 추정 결과를 저장하고 스트림으로 알린다."""
        doc, _ = self._prepare(check(LOCATION_ESTIMATE, raw, "estimate"))
        if doc["tracking_state"] == "LOST" and doc["position"] is not None:
            raise bad_request("position must be null while tracking_state is LOST")
        last = self._latest(doc["event_id"])
        if last is not None:
            if last["track_id"] != doc["track_id"]:
                raise ApiError(409, "TRACK_CONFLICT", "the event already has another track_id")
            if doc["timestamp"] == last["timestamp"]:
                return "duplicate"
            if doc["timestamp"] < last["timestamp"]:
                return "ignored"
        with self.service.transaction():
            self._save(doc, validate=False)
        return "applied"

    def _save(self, doc: dict[str, Any], *, validate: bool = True) -> None:
        if validate:
            check(LOCATION_ESTIMATE, doc, "estimate")
        self.db.execute(
            "INSERT INTO estimates (session, event_id, timestamp, received, doc) "
            "VALUES (?, ?, ?, ?, ?)",
            (doc["session_id"], doc["event_id"], doc["timestamp"], self.service.now(),
             _dumps(doc)),
        )
        self.service.mark_changed("location")

    # --- 조회 -------------------------------------------------------------

    def _latest(self, event_id: str) -> dict[str, Any] | None:
        row = self.db.execute(
            "SELECT doc FROM estimates WHERE event_id = ? ORDER BY timestamp DESC LIMIT 1",
            (event_id,),
        ).fetchone()
        return None if row is None else json.loads(row["doc"])

    def current(self, event_id: str) -> dict[str, Any]:
        self._event(event_id)
        estimate = self._latest(event_id)
        if estimate is None:
            raise ApiError(404, "LOCATION_NOT_FOUND", "The event has no location estimate yet")
        return estimate

    def _active(self) -> list[Any]:
        """진행 중인 이벤트마다 가장 최근의 추정 결과."""
        return self.db.execute(
            "SELECT seq, received, doc FROM estimates WHERE seq IN ("
            " SELECT MAX(l.seq) FROM estimates l JOIN events e ON e.event_id = l.event_id"
            " WHERE e.session = ? AND e.status = 'ACTIVE' GROUP BY l.event_id) ORDER BY seq",
            (self.service.session_id,),
        ).fetchall()

    # --- 스트림 -----------------------------------------------------------

    def message_id(self, seq: int) -> str:
        return f"loc-{self.service.epoch}-{seq:08d}"

    def resume_from(self, last_event_id: str | None) -> tuple[int, list[tuple[int, str]]]:
        """(이어서 보낼 위치, 먼저 보낼 현재 상태)를 반환한다."""
        end = self.db.execute("SELECT MAX(seq) FROM estimates").fetchone()[0] or 0
        match = re.fullmatch(rf"loc-{self.service.epoch}-(\d{{1,18}})", last_event_id or "")
        if match and int(match[1]) <= end:
            return int(match[1]), []
        return end, [(row["seq"], row["doc"]) for row in self._active()]

    def after(self, seq: int, limit: int = 200) -> list[tuple[int, str]]:
        rows = self.db.execute(
            "SELECT seq, doc FROM estimates WHERE session = ? AND seq > ? ORDER BY seq LIMIT ?",
            (self.service.session_id, seq, limit),
        )
        return [tuple(row) for row in rows]

    # --- 장애 처리 --------------------------------------------------------

    def tick(self) -> None:
        """E의 출력이 끊기면 마지막 위치가 현재 위치로 보이지 않게 LOST로 바꾼다."""
        now = self.service.now()
        overdue = []
        for row in self._active():
            doc, silent = json.loads(row["doc"]), now - row["received"]
            if doc["tracking_state"] != "LOST" and silent >= self.service.settings.location_lost_s:
                overdue.append((doc, silent))
        if not overdue:
            return
        with self.service.transaction():
            for doc, silent in overdue:
                self._save({
                    **doc,
                    # E의 시각을 기준으로 늘려야 재생 데이터에서도 이후의 결과를 받을 수 있다.
                    "timestamp": iso(parse_time(doc["timestamp"]) + silent),
                    "status": "UNAVAILABLE",
                    "tracking_state": "LOST",
                    "position": None,
                    "uncertainty": None,
                    "quality": 0,
                    "contributing_sensor_ids": [],
                    "rejected_sensor_ids": [],
                    "diagnostics": {"residual_rmse_db": None, "geometry_dop": None},
                })


def _dumps(value: Any) -> str:
    return json.dumps(value, ensure_ascii=False, separators=(",", ":"), allow_nan=False)
