"""AI 학습용 DB. 운영 DB와 파일, 연결, 트랜잭션을 공유하지 않는다.

이 모듈은 동기 코드이며 이벤트 루프에서 직접 호출하지 않는다. training_api가 전용 스레드에서
실행한다. 특징 계산은 C, 학습은 A가 담당하고 여기서는 저장과 조회만 한다.
"""

from __future__ import annotations

import hashlib
import json
import logging
import math
import os
import re
import shutil
import sqlite3
import threading
import time
from collections import Counter
from collections.abc import Iterable, Iterator
from contextlib import contextmanager, suppress
from pathlib import Path
from typing import Any

from .contract import FEATURE_WINDOW, ApiError, bad_request, check, iso, normalize_time, parse_time

log = logging.getLogger("rf_backend.training")

APPLICATION_ID = 0x52465452
VERSION = 1
FEATURES = (
    "mean_rssi_dbm", "max_rssi_dbm", "noise_floor_dbm", "occupancy_ratio", "active_bin_ratio",
    "spectral_entropy", "burst_count", "mean_burst_ms", "rssi_delta_db",
)
PHASES = ("BASELINE_EMPTY", "BASELINE_PRE_EXAM", "VALIDATION_NORMAL", "INJECTED_ANOMALY", "LIVE")
TRUTHS = ("NORMAL", "ANOMALY", "UNKNOWN")
SOURCES = ("REAL", "SYNTHETIC", "UNKNOWN")
LABEL_STATUSES = ("CANDIDATE", "VERIFIED", "REJECTED", "WITHDRAWN")
MAX_BATCH = 5000
MAX_ERRORS_KEPT = 10_000
NAME = re.compile(r"[A-Za-z0-9][A-Za-z0-9._-]{0,63}")

_COLUMNS = (
    "sample_id", "session_id", "sensor_id", "band_name", "timestamp", "epoch_ms",
    "window_seconds", "start_mhz", "end_mhz", *FEATURES, "phase", "scenario", "ground_truth",
)


_opening = threading.Lock()


def _one_of(values: Iterable[str]) -> str:
    return "(" + ", ".join(f"'{v}'" for v in values) + ")"


SCHEMA = f"""
CREATE TABLE collection_sessions (
  session_id TEXT PRIMARY KEY,
  display_name TEXT,
  source TEXT NOT NULL DEFAULT 'UNKNOWN' CHECK (source IN {_one_of(SOURCES)}),
  started_at TEXT, ended_at TEXT,
  config TEXT, raw_uri TEXT, raw_sha256 TEXT, note TEXT,
  created_at TEXT NOT NULL, updated_at TEXT NOT NULL);
CREATE TABLE sensor_metadata (
  session_id TEXT NOT NULL REFERENCES collection_sessions,
  sensor_id TEXT NOT NULL,
  display_name TEXT, location TEXT, hardware TEXT, antenna TEXT,
  x_m REAL, y_m REAL, z_m REAL, settings TEXT, updated_at TEXT NOT NULL,
  PRIMARY KEY (session_id, sensor_id));
CREATE TABLE feature_windows (
  window_id INTEGER PRIMARY KEY AUTOINCREMENT,
  sample_id TEXT NOT NULL,
  session_id TEXT NOT NULL, sensor_id TEXT NOT NULL, band_name TEXT NOT NULL,
  timestamp TEXT NOT NULL, epoch_ms INTEGER NOT NULL,
  window_seconds REAL NOT NULL, start_mhz REAL NOT NULL, end_mhz REAL NOT NULL,
  {", ".join(f"{f} {'INTEGER' if f == 'burst_count' else 'REAL'} NOT NULL" for f in FEATURES)},
  phase TEXT NOT NULL CHECK (phase IN {_one_of(PHASES)}),
  scenario TEXT,
  ground_truth TEXT NOT NULL CHECK (ground_truth IN {_one_of(TRUTHS)}),
  received_at TEXT NOT NULL,
  UNIQUE (session_id, sample_id),
  UNIQUE (session_id, sensor_id, band_name, timestamp),
  FOREIGN KEY (session_id, sensor_id) REFERENCES sensor_metadata);
CREATE INDEX windows_by_time ON feature_windows (timestamp);
-- session_id와 event_id는 운영 DB의 값이지만 외래키로 묶지 않는다. 특징보다 먼저 올 수도 있다.
CREATE TABLE data_labels (
  label_id INTEGER PRIMARY KEY AUTOINCREMENT,
  source TEXT NOT NULL CHECK (source IN ('DISMISSED_REVIEW', 'MANUAL')),
  status TEXT NOT NULL CHECK (status IN {_one_of(LABEL_STATUSES)}),
  label TEXT NOT NULL CHECK (label IN {_one_of(TRUTHS)}),
  session_id TEXT NOT NULL, sensor_id TEXT NOT NULL, band_name TEXT NOT NULL,
  start_at TEXT NOT NULL, end_at TEXT NOT NULL,
  event_id TEXT, event TEXT, verified_by TEXT, verified_at TEXT, note TEXT,
  created_at TEXT NOT NULL, updated_at TEXT NOT NULL,
  UNIQUE (event_id, sensor_id),
  CHECK (status != 'VERIFIED' OR (label != 'UNKNOWN' AND verified_by IS NOT NULL)));
CREATE INDEX labels_by_channel ON data_labels (session_id, sensor_id, band_name, status);
CREATE TABLE datasets (
  dataset_id INTEGER PRIMARY KEY AUTOINCREMENT,
  name TEXT NOT NULL, version INTEGER NOT NULL,
  description TEXT, created_by TEXT, filters TEXT NOT NULL, summary TEXT NOT NULL,
  sample_count INTEGER NOT NULL, sha256 TEXT NOT NULL, created_at TEXT NOT NULL,
  UNIQUE (name, version));
-- 라벨은 나중에 바뀔 수 있으므로 만든 시점의 값을 함께 고정한다.
CREATE TABLE dataset_samples (
  dataset_id INTEGER NOT NULL REFERENCES datasets,
  position INTEGER NOT NULL,
  window_id INTEGER NOT NULL REFERENCES feature_windows,
  sample_id TEXT NOT NULL,
  ground_truth TEXT NOT NULL,
  PRIMARY KEY (dataset_id, position), UNIQUE (dataset_id, sample_id)) WITHOUT ROWID;
-- 저장하지 않은 줄의 이유. 계약이 요구하는 수집 오류 기록이다.
CREATE TABLE ingest_errors (
  fingerprint TEXT PRIMARY KEY, session_id TEXT, sensor_id TEXT, sample_id TEXT,
  code TEXT NOT NULL, message TEXT NOT NULL, received_at TEXT NOT NULL);
-- 사람이 검증한 라벨이 우선이다. LIVE는 검증 전까지 C가 보낸 값과 관계없이 UNKNOWN이다.
CREATE VIEW labeled_windows AS
SELECT w.*, s.source, COALESCE(
  (SELECT l.label FROM data_labels l
   WHERE l.session_id = w.session_id AND l.sensor_id = w.sensor_id
     AND l.band_name = w.band_name AND l.status = 'VERIFIED'
     AND w.timestamp BETWEEN l.start_at AND l.end_at
   ORDER BY l.verified_at DESC, l.label_id DESC LIMIT 1),
  CASE w.phase WHEN 'LIVE' THEN 'UNKNOWN' ELSE w.ground_truth END) AS truth
FROM feature_windows w JOIN collection_sessions s USING (session_id);
"""


def dumps(value: Any) -> str:
    return json.dumps(value, ensure_ascii=False, separators=(",", ":"), allow_nan=False)


# --- 파일 관리 -------------------------------------------------------------


def _connect(path: str) -> sqlite3.Connection:
    db = sqlite3.connect(path, isolation_level=None, check_same_thread=False, timeout=5)
    db.row_factory = sqlite3.Row
    return db


def open_db(path: str, *, create: bool = True) -> sqlite3.Connection:
    """학습용 DB를 연다. 다른 용도의 DB 파일이면 변경하지 않고 거부한다."""
    with _opening:  # 읽기와 쓰기 스레드가 동시에 초기화하지 않게 한다.
        return _open(path, create)


def _open(path: str, create: bool) -> sqlite3.Connection:
    if create:
        Path(path).parent.mkdir(parents=True, exist_ok=True)
    elif not Path(path).is_file():
        raise sqlite3.DatabaseError(f"{path} does not exist")
    db = _connect(path)
    try:
        if not _is_training(db):
            if not create or db.execute("SELECT COUNT(*) FROM sqlite_master").fetchone()[0]:
                raise sqlite3.DatabaseError(f"{path} is not an RF training database")
            db.execute("PRAGMA journal_mode=WAL")
            db.execute("BEGIN IMMEDIATE")
            if not _is_training(db):  # 다른 연결이 먼저 초기화했을 수 있다.
                for statement in _statements(SCHEMA):
                    db.execute(statement)
                db.execute(f"PRAGMA application_id = {APPLICATION_ID}")
                db.execute(f"PRAGMA user_version = {VERSION}")
            db.execute("COMMIT")
        version = db.execute("PRAGMA user_version").fetchone()[0]
        if version != VERSION:
            raise sqlite3.DatabaseError(f"unsupported training database version {version}")
        db.execute("PRAGMA synchronous=NORMAL")
        db.execute("PRAGMA foreign_keys=ON")
    except BaseException:
        db.close()
        raise
    return db


def _is_training(db: sqlite3.Connection) -> bool:
    return db.execute("PRAGMA application_id").fetchone()[0] == APPLICATION_ID


def _statements(script: str) -> Iterator[str]:
    text = ""
    for line in script.splitlines(keepends=True):
        text += line
        if sqlite3.complete_statement(text):
            yield text
            text = ""


def verify(path: str) -> None:
    db = open_db(path, create=False)
    try:
        result = db.execute("PRAGMA integrity_check(1)").fetchone()[0]
        if result != "ok" or db.execute("PRAGMA foreign_key_check").fetchone():
            raise sqlite3.DatabaseError(f"{path} is damaged: {result}")
    finally:
        db.close()


def backup(path: str, target: str) -> str:
    """서버가 실행 중이어도 일관된 사본을 만든다. 기존 파일은 덮어쓰지 않는다."""
    if Path(target).exists():
        raise FileExistsError(f"{target} already exists")
    Path(target).parent.mkdir(parents=True, exist_ok=True)
    partial = f"{target}.partial"
    Path(partial).unlink(missing_ok=True)
    source = open_db(path, create=False)
    try:
        copy = _connect(partial)
        try:
            source.backup(copy)
            copy.execute("PRAGMA journal_mode=DELETE")  # 파일 하나로 완결되게 한다.
        finally:
            copy.close()
    finally:
        source.close()
    verify(partial)
    os.replace(partial, target)
    return target


def set_aside(path: str, reason: str) -> str | None:
    """현재 DB를 지우지 않고 이름을 바꿔 보관한다."""
    if not Path(path).exists():
        return None
    kept = f"{path}.{reason}-{time.strftime('%Y%m%d-%H%M%S')}-{time.time_ns() % 1000000:06d}"
    with suppress(sqlite3.Error):
        db = _connect(path)
        try:
            db.execute("PRAGMA wal_checkpoint(TRUNCATE)")
        finally:
            db.close()
    for suffix in ("-wal", "-shm", ""):
        if Path(path + suffix).exists():
            os.replace(path + suffix, kept + suffix)
    return kept


def restore(path: str, source: str) -> str | None:
    """백업을 검사한 뒤 교체한다. 교체 전 DB의 보관 경로를 반환한다."""
    if Path(path).resolve() == Path(source).resolve():
        raise ValueError("backup and database must be different files")
    verify(source)
    partial = f"{path}.partial"
    Path(partial).unlink(missing_ok=True)
    backup(source, partial)
    kept = set_aside(path, "before-restore")
    os.replace(partial, path)
    open_db(path).close()
    return kept


# --- 입력 검사 -------------------------------------------------------------


def parse_window(raw: Any) -> tuple[Any, ...]:
    """계약과 A의 로더가 요구하는 조건을 모두 검사하고 저장할 값으로 바꾼다."""
    check(FEATURE_WINDOW, raw, "window")
    band, features, collection = raw["band"], raw["features"], raw["collection"]
    names = (raw["sample_id"], raw["sensor_id"], band["name"], collection["session_id"])
    if not all(map(_encodable, (*names, collection["scenario"] or ""))):
        raise bad_request("window: text contains invalid Unicode")
    if any(not name.strip() for name in names):
        raise bad_request("window: identifiers must not be blank")
    if not isinstance(features["burst_count"], int) or features["burst_count"] >= 2**63:
        raise bad_request("window features/burst_count: must be written as an integer")
    try:
        numbers = [float(features[f]) if f != "burst_count" else features[f] for f in FEATURES]
        spec = [float(v) for v in (raw["window_seconds"], band["start_mhz"], band["end_mhz"])]
    except OverflowError:
        raise bad_request("window: number is out of range") from None
    if not all(math.isfinite(v) for v in (*numbers, *spec)):
        raise bad_request("window: NaN and Infinity are not allowed")
    if spec[1] >= spec[2]:
        raise bad_request("window band: start_mhz must be lower than end_mhz")
    epoch = parse_time(raw["timestamp"])
    return (
        raw["sample_id"], collection["session_id"], raw["sensor_id"], band["name"], iso(epoch),
        round(epoch * 1000), *spec, *numbers,
        collection["phase"], collection["scenario"], collection["ground_truth"],
    )


def _encodable(value: str) -> bool:
    try:
        value.encode()
    except UnicodeEncodeError:
        return False
    return True


def _clean(value: str) -> str:
    return value.encode("utf-8", "replace").decode()


def to_record(row: sqlite3.Row, *, sample_id: str, truth: str) -> dict[str, Any]:
    return {
        "schema_version": "1.0",
        "sample_id": sample_id,
        "timestamp": row["timestamp"],
        "sensor_id": row["sensor_id"],
        "window_seconds": row["window_seconds"],
        "band": {"name": row["band_name"], "start_mhz": row["start_mhz"],
                 "end_mhz": row["end_mhz"]},
        "features": {f: row[f] for f in FEATURES},
        "collection": {"session_id": row["session_id"], "phase": row["phase"],
                       "scenario": row["scenario"], "ground_truth": truth},
    }


def fields(body: Any, required: Iterable[str], optional: Iterable[str]) -> dict[str, Any]:
    required = set(required)
    if not isinstance(body, dict):
        raise bad_request("body must be an object")
    if missing := required - set(body):
        raise bad_request(f"missing fields: {', '.join(sorted(missing))}")
    if unknown := set(body) - required - set(optional):
        raise bad_request(f"unknown fields: {', '.join(sorted(unknown))[:200]}")
    return body


def text(value: Any, name: str, *, null: bool = False, limit: int = 1000) -> str | None:
    if value is None and null:
        return None
    if not isinstance(value, str) or not value.strip() or len(value) > limit \
            or not _encodable(value):
        raise bad_request(f"{name} must be a non-empty string up to {limit} characters")
    return value


def choice(value: Any, name: str, allowed: Iterable[str]) -> str:
    if value not in tuple(allowed):
        raise bad_request(f"{name} must be one of {', '.join(allowed)}")
    return value


def document(value: Any, name: str) -> str | None:
    if value is None:
        return None
    encoded = dumps(value) if isinstance(value, dict) else ""
    if not _encodable(encoded) or not 0 < len(encoded.encode()) <= 16_384:
        raise bad_request(f"{name} must be a JSON object up to 16 KiB")
    return encoded


FILTERS = {
    "session_ids": "session_id", "sensor_ids": "sensor_id", "band_names": "band_name",
    "phases": "phase", "ground_truths": "truth", "sources": "source",
}
_ALLOWED = {"phases": PHASES, "ground_truths": TRUTHS, "sources": SOURCES}


def normalize_filters(raw: Any) -> dict[str, Any]:
    raw = fields(raw, (), (*FILTERS, "start", "end"))
    result: dict[str, Any] = {}
    for name in FILTERS:
        values = raw.get(name)
        if values is None:
            continue
        if not isinstance(values, list) or not 1 <= len(values) <= 200:
            raise bad_request(f"{name} must be a list of 1 to 200 values")
        for value in values:
            text(value, name)
            if name in _ALLOWED:
                choice(value, name, _ALLOWED[name])
        result[name] = sorted(set(values))
    for name in ("start", "end"):
        if raw.get(name) is not None:
            result[name] = normalize_time(raw[name], name)
    return result


def _where(filters: dict[str, Any]) -> tuple[str, list[Any]]:
    """시작 시각은 포함하고 끝 시각은 포함하지 않는다."""
    parts, args = ["1"], []
    for name, column in FILTERS.items():
        if name in filters:
            parts.append(f"{column} IN ({', '.join('?' * len(filters[name]))})")
            args += filters[name]
    if "start" in filters:
        parts.append("timestamp >= ?")
        args.append(filters["start"])
    if "end" in filters:
        parts.append("timestamp < ?")
        args.append(filters["end"])
    return " AND ".join(parts), args


# --- 저장소 ----------------------------------------------------------------


class TrainingStore:
    """연결 하나. 스레드마다 별도의 인스턴스를 사용한다."""

    def __init__(self, path: str, *, min_free_bytes: int = 0) -> None:
        self.path = path
        self.min_free_bytes = min_free_bytes
        self._db: sqlite3.Connection | None = None
        self._file: tuple[int, int] | None = None

    @property
    def db(self) -> sqlite3.Connection:
        try:
            stat = os.stat(self.path)
            current = (stat.st_dev, stat.st_ino)
        except FileNotFoundError:
            current = None
        if self._db is not None and current != self._file:
            self.close()  # 복구나 초기화로 파일이 교체되었다.
        if self._db is None:
            self._db = open_db(self.path)
            stat = os.stat(self.path)
            self._file = (stat.st_dev, stat.st_ino)
        return self._db

    def close(self) -> None:
        if self._db is not None:
            with suppress(sqlite3.Error):
                self._db.close()
            self._db = None

    def interrupt(self) -> None:
        if self._db is not None:
            self._db.interrupt()

    @contextmanager
    def _transaction(self) -> Iterator[sqlite3.Connection]:
        db = self.db
        if shutil.disk_usage(Path(self.path).parent).free < self.min_free_bytes:
            # 디스크를 모두 사용하면 운영 DB도 저장하지 못한다.
            raise ApiError(503, "TRAINING_STORAGE_FULL", "not enough free disk space")
        db.execute("BEGIN IMMEDIATE")
        try:
            yield db
            db.execute("COMMIT")
        except BaseException:
            if db.in_transaction:
                db.execute("ROLLBACK")
            raise

    @staticmethod
    def _now() -> str:
        return iso(time.time())

    # --- 세션과 센서 ------------------------------------------------------

    def put_session(self, body: Any) -> dict[str, Any]:
        names = ("display_name", "source", "started_at", "ended_at", "config", "raw_uri",
                 "raw_sha256", "note")
        body = fields(body, ("session_id",), names)
        session_id = text(body["session_id"], "session_id")
        values: dict[str, Any] = {}
        for name in names:
            if name not in body:
                continue
            value = body[name]
            if name == "source":
                values[name] = choice(value, name, SOURCES)
            elif name in ("started_at", "ended_at"):
                values[name] = normalize_time(value, name)
            elif name == "config":
                values[name] = document(value, name)
            else:
                values[name] = text(value, name, null=True)
        digest = values.get("raw_sha256")
        if digest is not None and not re.fullmatch(r"[0-9a-f]{64}", digest):
            raise bad_request("raw_sha256 must be 64 lowercase hex characters")
        with self._transaction() as db:
            self._ensure_session(session_id)
            current = db.execute(
                "SELECT * FROM collection_sessions WHERE session_id = ?", (session_id,)).fetchone()
            used = db.execute(
                "SELECT 1 FROM feature_windows WHERE session_id = ? LIMIT 1", (session_id,)
            ).fetchone()
            for name, unset in (("config", None), ("source", "UNKNOWN")):
                if (used and name in values and current[name] != unset
                        and _canonical(name, current[name]) != _canonical(name, values[name])):
                    raise ApiError(409, "SESSION_CONFLICT",
                                   f"{name} cannot change after windows are stored; "
                                   "use a new session_id")
            start = values.get("started_at", current["started_at"])
            end = values.get("ended_at", current["ended_at"])
            if start and end and end < start:
                raise bad_request("ended_at must not be earlier than started_at")
            self._update("collection_sessions", "session_id = ?", (session_id,), values)
        return self.sessions(session_id)[0]

    def put_sensor(self, body: Any) -> dict[str, Any]:
        names = ("display_name", "location", "hardware", "antenna", "position", "settings")
        body = fields(body, ("session_id", "sensor_id"), names)
        key = text(body["session_id"], "session_id"), text(body["sensor_id"], "sensor_id")
        values: dict[str, Any] = {}
        for name in names:
            if name not in body:
                continue
            if name == "settings":
                values[name] = document(body[name], name)
            elif name == "position":
                values |= _position(body[name])
            else:
                values[name] = text(body[name], name, null=True)
        with self._transaction():
            self._ensure_session(key[0])
            self._ensure_sensor(*key)
            self._update("sensor_metadata", "session_id = ? AND sensor_id = ?", key, values)
        return next(s for s in self.sensors(key[0]) if s["sensor_id"] == key[1])

    def _update(self, table: str, where: str, key: tuple[Any, ...], values: dict[str, Any]) -> None:
        # 열 이름은 위의 고정된 목록에서만 온다.
        values = {**values, "updated_at": self._now()}
        self.db.execute(
            f"UPDATE {table} SET {', '.join(f'{n} = ?' for n in values)} WHERE {where}",
            (*values.values(), *key))

    def _ensure_session(self, session_id: str) -> None:
        now = self._now()
        self.db.execute(
            "INSERT OR IGNORE INTO collection_sessions (session_id, created_at, updated_at) "
            "VALUES (?, ?, ?)", (session_id, now, now))

    def _ensure_sensor(self, session_id: str, sensor_id: str) -> None:
        self.db.execute(
            "INSERT OR IGNORE INTO sensor_metadata (session_id, sensor_id, updated_at) "
            "VALUES (?, ?, ?)", (session_id, sensor_id, self._now()))

    def sessions(self, session_id: str | None = None) -> list[dict[str, Any]]:
        rows = self.db.execute(
            "SELECT s.*, (SELECT COUNT(*) FROM feature_windows w WHERE w.session_id = s.session_id)"
            " AS window_count FROM collection_sessions s WHERE (:id IS NULL OR s.session_id = :id) "
            "ORDER BY COALESCE(s.started_at, s.created_at) DESC, s.session_id", {"id": session_id})
        return [{**dict(r), "config": _load(r["config"])} for r in rows]

    def sensors(self, session_id: str | None = None) -> list[dict[str, Any]]:
        rows = self.db.execute(
            "SELECT * FROM sensor_metadata WHERE (:id IS NULL OR session_id = :id) "
            "ORDER BY session_id, sensor_id", {"id": session_id})
        result = []
        for row in rows:
            item = {**dict(row), "settings": _load(row["settings"])}
            x, y, z = (item.pop(k) for k in ("x_m", "y_m", "z_m"))
            item["position"] = None if x is None else {"x_m": x, "y_m": y, "z_m": z}
            result.append(item)
        return result

    # --- 특징 윈도우 ------------------------------------------------------

    def ingest(self, rows: list[Any]) -> dict[str, Any]:
        """줄마다 따로 판정한다. 잘못된 줄은 저장하지 않고 이유를 기록한다.

        파싱하지 못한 줄은 호출하는 쪽에서 ApiError 객체로 바꿔 전달한다.
        """
        parsed: list[tuple[Any, ...] | ApiError] = []
        for raw in rows:
            try:
                parsed.append(raw if isinstance(raw, ApiError) else parse_window(raw))
            except ApiError as exc:
                parsed.append(exc)
        counts = Counter(accepted=0, duplicate=0, rejected=0)
        errors = []
        with self._transaction() as db:
            seen: dict[tuple[str, str, str], tuple[Any, ...]] = {}
            for index, (raw, item) in enumerate(zip(rows, parsed, strict=True)):
                try:
                    if isinstance(item, ApiError):
                        raise item
                    counts[self._insert(item, seen)] += 1
                except ApiError as exc:
                    counts["rejected"] += 1
                    errors.append(self._record_error(index, raw, exc))
            if errors:
                db.execute(
                    "DELETE FROM ingest_errors WHERE rowid <= "
                    "(SELECT MAX(rowid) FROM ingest_errors) - ?", (MAX_ERRORS_KEPT,))
        return {**counts, "errors": errors}

    def _insert(self, values: tuple[Any, ...], seen: dict[Any, tuple[Any, ...]]) -> str:
        item = dict(zip(_COLUMNS, values, strict=True))
        channel = item["session_id"], item["sensor_id"], item["band_name"]
        spec = item["window_seconds"], item["start_mhz"], item["end_mhz"]
        if channel not in seen:
            row = self.db.execute(
                "SELECT window_seconds, start_mhz, end_mhz FROM feature_windows "
                "WHERE session_id = ? AND sensor_id = ? AND band_name = ? LIMIT 1", channel
            ).fetchone()
            seen[channel] = tuple(row) if row else spec
            if row is None:
                self._ensure_session(channel[0])
                self._ensure_sensor(*channel[:2])
        if seen[channel] != spec:
            raise ApiError(409, "CHANNEL_SPEC_CONFLICT",
                           "band range or window_seconds changed; use a new session_id")
        inserted = self.db.execute(
            f"INSERT INTO feature_windows ({', '.join(_COLUMNS)}, received_at) "
            f"VALUES ({', '.join('?' * (len(_COLUMNS) + 1))}) ON CONFLICT DO NOTHING",
            (*values, self._now())).rowcount
        if inserted:
            return "accepted"
        same = self.db.execute(
            f"SELECT {', '.join(_COLUMNS)} FROM feature_windows WHERE session_id = ? AND "
            "(sample_id = ? OR (sensor_id = ? AND band_name = ? AND timestamp = ?))",
            (item["session_id"], item["sample_id"], *channel[1:], item["timestamp"])).fetchall()
        if [tuple(row) for row in same] == [values]:
            return "duplicate"
        raise ApiError(409, "WINDOW_CONFLICT",
                       "sample_id or channel timestamp already exists with different values")

    def _record_error(self, index: int, raw: Any, exc: ApiError) -> dict[str, Any]:
        def pick(*path: str) -> str | None:
            value = raw
            for key in path:
                value = value.get(key) if isinstance(value, dict) else None
            return _clean(value[:200]) if isinstance(value, str) else None

        sample_id = pick("sample_id")
        message = _clean(exc.message[:500])
        source = exc.message if isinstance(raw, ApiError) else dumps(raw)
        fingerprint = hashlib.sha256(f"{exc.code}\0{source}".encode("utf-8", "replace"))
        # 재전송으로 오류 수가 늘지 않게 같은 줄은 한 번만 기록한다.
        self.db.execute(
            "INSERT OR IGNORE INTO ingest_errors VALUES (?, ?, ?, ?, ?, ?, ?)",
            (fingerprint.hexdigest(), pick("collection", "session_id"), pick("sensor_id"),
             sample_id, exc.code, message, self._now()))
        return {"index": index, "sample_id": sample_id, "code": exc.code,
                "message": message, "status": exc.status}

    def windows(self, filters: dict[str, Any], *, after: int = 0, limit: int = 500
                ) -> dict[str, Any]:
        where, args = _where(filters)
        rows = self.db.execute(
            f"SELECT * FROM labeled_windows WHERE {where} AND window_id > ? "
            "ORDER BY window_id LIMIT ?", (*args, after, limit)).fetchall()
        return {
            "windows": [{
                "window_id": r["window_id"],
                "reported_ground_truth": r["ground_truth"],
                "source": r["source"],
                "record": to_record(r, sample_id=r["sample_id"], truth=r["truth"]),
            } for r in rows],
            "next": rows[-1]["window_id"] if len(rows) == limit else None,
        }

    # --- 라벨 -------------------------------------------------------------

    def sync_candidates(self, events: list[dict[str, Any]]) -> dict[str, int]:
        """운영 DB에서 읽은 리뷰를 오탐 검토 후보로 옮긴다. 정상 라벨로 바꾸지 않는다."""
        counts = Counter(candidates=0, withdrawn=0)
        with self._transaction() as db:
            now = self._now()
            for item in events:
                event = item["event"]
                if event["review_status"] != "DISMISSED":
                    counts["withdrawn"] += db.execute(
                        "UPDATE data_labels SET status = 'WITHDRAWN', updated_at = ? "
                        "WHERE event_id = ? AND status = 'CANDIDATE'",
                        (now, event["event_id"])).rowcount
                    continue
                kept = {k: event[k] for k in (
                    "event_id", "status", "state", "anomaly_score", "reason_codes")}
                kept |= {"reviewed_at": item["reviewed_at"], "review_note": item["note"]}
                for sensor_id in event["sensor_ids"]:
                    # 이미 사람이 판정한 라벨은 바꾸지 않는다.
                    db.execute(
                        "INSERT INTO data_labels (source, status, label, session_id, sensor_id, "
                        "band_name, start_at, end_at, event_id, event, created_at, updated_at) "
                        "VALUES ('DISMISSED_REVIEW', 'CANDIDATE', 'UNKNOWN', ?,?,?,?,?,?,?,?,?) "
                        "ON CONFLICT (event_id, sensor_id) DO UPDATE SET status = 'CANDIDATE', "
                        "start_at = excluded.start_at, end_at = excluded.end_at, "
                        "event = excluded.event, updated_at = excluded.updated_at "
                        "WHERE status IN ('CANDIDATE', 'WITHDRAWN')",
                        (item["session_id"], sensor_id, event["band_name"], event["started_at"],
                         event["ended_at"] or event["updated_at"], event["event_id"], dumps(kept),
                         now, now))
            counts["candidates"] = db.execute(
                "SELECT COUNT(*) FROM data_labels WHERE status = 'CANDIDATE'").fetchone()[0]
        return dict(counts)

    def add_label(self, body: Any) -> dict[str, Any]:
        """사람이 구간을 직접 확인하고 등록하는 라벨."""
        body = fields(body, ("session_id", "sensor_id", "band_name", "start_at", "end_at",
                             "label", "verified_by"), ("note",))
        start, end = (normalize_time(text(body[k], k), k) for k in ("start_at", "end_at"))
        if end < start:
            raise bad_request("end_at must not be earlier than start_at")
        channel = [text(body[k], k) for k in ("session_id", "sensor_id", "band_name")]
        label = choice(body["label"], "label", ("NORMAL", "ANOMALY"))
        person, note = text(body["verified_by"], "verified_by"), text(
            body.get("note"), "note", null=True)
        with self._transaction() as db:
            if not db.execute(
                "SELECT 1 FROM feature_windows WHERE session_id = ? AND sensor_id = ? "
                "AND band_name = ? AND timestamp BETWEEN ? AND ? LIMIT 1", (*channel, start, end)
            ).fetchone():
                raise ApiError(404, "WINDOWS_NOT_FOUND", "no stored window is in this range")
            now = self._now()
            label_id = db.execute(
                "INSERT INTO data_labels (source, status, label, session_id, sensor_id, band_name,"
                " start_at, end_at, verified_by, verified_at, note, created_at, updated_at) "
                "VALUES ('MANUAL', 'VERIFIED', ?,?,?,?,?,?,?,?,?,?,?)",
                (label, *channel, start, end, person, now, note, now, now)).lastrowid
        return self.labels(label_id=label_id)[0]

    def decide_label(self, label_id: int, body: Any) -> dict[str, Any]:
        body = fields(body, ("status", "verified_by"), ("label", "note"))
        status = choice(body["status"], "status", ("VERIFIED", "REJECTED"))
        label = "UNKNOWN"
        if status == "VERIFIED":
            label = choice(body.get("label"), "label", ("NORMAL", "ANOMALY"))
        elif body.get("label") is not None:
            raise bad_request("label is only allowed when status is VERIFIED")
        person, note = text(body["verified_by"], "verified_by"), text(
            body.get("note"), "note", null=True)
        with self._transaction() as db:
            row = db.execute("SELECT * FROM data_labels WHERE label_id = ?", (label_id,)).fetchone()
            if row is None:
                raise ApiError(404, "LABEL_NOT_FOUND", "label does not exist")
            if row["status"] == "WITHDRAWN":
                raise ApiError(409, "LABEL_WITHDRAWN", "the supervisor withdrew the dismissal")
            if row["event"] and json.loads(row["event"])["status"] == "ACTIVE":
                raise ApiError(409, "EVENT_ACTIVE", "sync again after the event is resolved")
            now = self._now()
            db.execute(
                "UPDATE data_labels SET status = ?, label = ?, verified_by = ?, verified_at = ?, "
                "note = ?, updated_at = ? WHERE label_id = ?",
                (status, label, person, now, note, now, label_id))
        return self.labels(label_id=label_id)[0]

    def labels(self, *, label_id: int | None = None, status: str | None = None,
               session_id: str | None = None, after: int = 0, limit: int = 500
               ) -> list[dict[str, Any]]:
        rows = self.db.execute(
            "SELECT l.*, (SELECT COUNT(*) FROM feature_windows w WHERE w.session_id = l.session_id"
            " AND w.sensor_id = l.sensor_id AND w.band_name = l.band_name"
            " AND w.timestamp BETWEEN l.start_at AND l.end_at) AS window_count "
            "FROM data_labels l WHERE (:id IS NULL OR label_id = :id) "
            "AND (:status IS NULL OR status = :status) "
            "AND (:session IS NULL OR session_id = :session) AND label_id > :after "
            "ORDER BY label_id LIMIT :limit",
            {"id": label_id, "status": status, "session": session_id, "after": after,
             "limit": limit})
        return [{**dict(r), "event": _load(r["event"])} for r in rows]

    # --- 통계 -------------------------------------------------------------

    def stats(self, filters: dict[str, Any], *, stride: float = 1.0) -> dict[str, Any]:
        where, args = _where(filters)
        db = self.db
        db.execute("BEGIN")  # 여러 조회가 같은 시점의 데이터를 보게 한다.
        try:
            summary = self._summary(f"SELECT * FROM labeled_windows WHERE {where}", args)
            quality = dict(db.execute(
                f"""WITH w AS (SELECT * FROM labeled_windows WHERE {where}),
                channel AS (SELECT epoch_ms - LAG(epoch_ms) OVER (
                    PARTITION BY session_id, sensor_id, band_name ORDER BY epoch_ms) AS step
                  FROM w),
                mixed AS (SELECT truth, window_seconds, epoch_ms,
                    LAG(truth) OVER o AS before, LAG(epoch_ms) OVER o AS before_ms
                  FROM w WHERE truth != 'UNKNOWN'
                  WINDOW o AS (PARTITION BY session_id, band_name ORDER BY epoch_ms, sensor_id))
                SELECT
                  (SELECT COUNT(*) FROM channel WHERE step > ? * 1500) AS gaps,
                  (SELECT COUNT(*) FROM mixed WHERE truth != before
                    AND epoch_ms - before_ms < window_seconds * 1000) AS normal_anomaly_overlaps,
                  (SELECT COUNT(*) FROM w WHERE mean_rssi_dbm > max_rssi_dbm) AS mean_above_max_rssi,
                  (SELECT COUNT(*) FROM w WHERE mean_rssi_dbm = 0 OR max_rssi_dbm = 0
                    OR noise_floor_dbm = 0) AS zero_dbm_values,
                  (SELECT COUNT(*) FROM w WHERE
                    (phase IN ('BASELINE_EMPTY', 'BASELINE_PRE_EXAM', 'VALIDATION_NORMAL')
                      AND truth != 'NORMAL') OR (phase = 'INJECTED_ANOMALY' AND truth != 'ANOMALY')
                  ) AS phase_truth_mismatches,
                  (SELECT COUNT(*) FROM w WHERE phase = 'LIVE' AND truth = 'UNKNOWN')
                    AS unverified_live""", (*args, stride)).fetchone())
            sessions = filters.get("session_ids")
            marks = f"WHERE session_id IN ({', '.join('?' * len(sessions))})" if sessions else ""

            def group(table: str, column: str) -> dict[str, int]:
                return dict(db.execute(
                    f"SELECT {column}, COUNT(*) FROM {table} {marks} GROUP BY 1 ORDER BY 1",
                    sessions or []).fetchall())

            return {"filters": filters, **summary, "quality": quality,
                    "labels_by_status": group("data_labels", "status"),
                    "rejected_by_code": group("ingest_errors", "code")}
        finally:
            db.execute("COMMIT")

    def _summary(self, query: str, args: list[Any]) -> dict[str, Any]:
        """query는 labeled_windows의 열과 truth를 반환해야 한다."""
        groups = self.db.execute(
            "SELECT sensor_id, band_name, phase, truth, source, session_id, COUNT(*) AS n, "
            f"MIN(timestamp) AS first, MAX(timestamp) AS last FROM ({query}) "
            "GROUP BY 1, 2, 3, 4, 5, 6", args).fetchall()
        channels: dict[tuple[str, str], Counter[str]] = {}
        for g in groups:
            channel = channels.setdefault((g["sensor_id"], g["band_name"]), Counter())
            channel[f"{g['phase']}/{g['truth']}"] += g["n"]

        def total(column: str) -> dict[str, int]:
            counter: Counter[str] = Counter()
            for g in groups:
                counter[g[column]] += g["n"]
            return dict(sorted(counter.items()))

        return {
            "window_count": sum(g["n"] for g in groups),
            "first_timestamp": min((g["first"] for g in groups), default=None),
            "last_timestamp": max((g["last"] for g in groups), default=None),
            "by_session": total("session_id"), "by_phase": total("phase"),
            "by_ground_truth": total("truth"), "by_source": total("source"),
            "channels": [{
                "sensor_id": sensor, "band_name": band, "window_count": counts.total(),
                "by_phase_and_truth": dict(sorted(counts.items())),
            } for (sensor, band), counts in sorted(channels.items())],
        }

    # --- 데이터셋 ---------------------------------------------------------

    def create_dataset(self, body: Any) -> dict[str, Any]:
        """조건에 맞는 윈도우와 현재 라벨을 새 버전으로 고정한다."""
        body = fields(body, ("name",), ("description", "created_by", "filters"))
        if not isinstance(body["name"], str) or not NAME.fullmatch(body["name"]):
            raise bad_request("name must be 1 to 64 letters, digits, '.', '_' or '-'")
        name = body["name"]
        description, author = (
            text(body.get(k), k, null=True) for k in ("description", "created_by"))
        filters = normalize_filters(body.get("filters") or {})
        # 검증되지 않은 데이터는 명시적으로 요청할 때만 넣는다.
        filters.setdefault("ground_truths", ["ANOMALY", "NORMAL"])
        where, args = _where(filters)
        with self._transaction() as db:
            latest = db.execute(
                "SELECT version, sha256 FROM datasets WHERE name = ? ORDER BY version DESC LIMIT 1",
                (name,)).fetchone()
            version = latest["version"] + 1 if latest else 1
            dataset_id = db.execute(
                "INSERT INTO datasets (name, version, description, created_by, filters, summary, "
                "sample_count, sha256, created_at) VALUES (?, ?, ?, ?, ?, '', 0, '', ?)",
                (name, version, description, author, dumps(filters), self._now())).lastrowid
            # sample_id는 세션 안에서만 고유하다. 파일 안에서 겹치면 세션 ID를 앞에 붙인다.
            count = db.execute(
                f"""INSERT INTO dataset_samples
                SELECT ?, ROW_NUMBER() OVER (
                    ORDER BY timestamp, session_id, band_name, sensor_id), window_id,
                  CASE WHEN COUNT(*) OVER (PARTITION BY sample_id) > 1
                    THEN session_id || ':' || sample_id ELSE sample_id END, truth
                FROM labeled_windows WHERE {where}""", (dataset_id, *args)).rowcount
            if not count:
                raise ApiError(409, "EMPTY_DATASET", "no labeled window matches the filters")
            mixed = db.execute(
                "SELECT w.sensor_id, w.band_name FROM dataset_samples d "
                "JOIN feature_windows w USING (window_id) WHERE d.dataset_id = ? GROUP BY 1, 2 "
                "HAVING MIN(start_mhz) != MAX(start_mhz) OR MIN(end_mhz) != MAX(end_mhz) "
                "OR MIN(window_seconds) != MAX(window_seconds) LIMIT 1", (dataset_id,)).fetchone()
            if mixed:
                raise ApiError(409, "CHANNEL_SPEC_CONFLICT",
                               f"{mixed[0]}/{mixed[1]} has different band ranges or window lengths")
            summary = self._summary(
                "SELECT w.*, d.ground_truth AS truth, s.source FROM dataset_samples d "
                "JOIN feature_windows w USING (window_id) "
                "JOIN collection_sessions s USING (session_id) WHERE d.dataset_id = ?",
                [dataset_id])
            sources = summary["by_source"]
            if "SYNTHETIC" in sources and len(sources) > 1 and "sources" not in filters:
                raise ApiError(409, "MIXED_SOURCES",
                               "synthetic and other data are mixed; set filters.sources")
            digest = hashlib.sha256()
            position = 0
            while lines := self._lines(dataset_id, position):
                position += len(lines)
                digest.update("".join(lines).encode())
            if latest and latest["sha256"] == digest.hexdigest():
                db.execute("DELETE FROM dataset_samples WHERE dataset_id = ?", (dataset_id,))
                db.execute("DELETE FROM datasets WHERE dataset_id = ?", (dataset_id,))
                version, result = latest["version"], "unchanged"
            else:
                db.execute(
                    "UPDATE datasets SET summary = ?, sample_count = ?, sha256 = ? "
                    "WHERE dataset_id = ?",
                    (dumps(summary), count, digest.hexdigest(), dataset_id))
                result = "created"
        return {"result": result, "dataset": self.dataset(name, version)}

    def datasets(self, name: str | None = None) -> list[dict[str, Any]]:
        rows = self.db.execute(
            "SELECT * FROM datasets WHERE (:id IS NULL OR name = :id) ORDER BY name, version DESC",
            {"id": name})
        return [{**dict(r), "filters": _load(r["filters"]), "summary": _load(r["summary"])}
                for r in rows]

    def dataset(self, name: str, version: int) -> dict[str, Any]:
        for item in self.datasets(name):
            if item["version"] == version:
                return item
        raise ApiError(404, "DATASET_NOT_FOUND", "dataset version does not exist")

    def _lines(self, dataset_id: int, position: int, limit: int = 1000) -> list[str]:
        rows = self.db.execute(
            "SELECT w.*, d.sample_id AS exported_id, d.ground_truth AS frozen_truth "
            "FROM dataset_samples d JOIN feature_windows w USING (window_id) "
            "WHERE d.dataset_id = ? AND d.position > ? ORDER BY d.position LIMIT ?",
            (dataset_id, position, limit))
        return [dumps(to_record(r, sample_id=r["exported_id"], truth=r["frozen_truth"])) + "\n"
                for r in rows]

    def export_page(self, dataset_id: int, position: int) -> list[str]:
        return self._lines(dataset_id, position)

    def health(self) -> dict[str, Any]:
        size = os.path.getsize(self.path) if self.db else 0
        return {"status": "ok", "schema_version": VERSION, "size_bytes": size}


class Exporter:
    """페이지를 이어 붙이며 저장된 해시와 비교한다."""

    def __init__(self, dataset: dict[str, Any]) -> None:
        self.dataset = dataset
        self.position = 0
        self._digest = hashlib.sha256()

    def next(self, store: TrainingStore) -> bytes:
        lines = store.export_page(self.dataset["dataset_id"], self.position)
        self.position += len(lines)
        data = "".join(lines).encode()
        self._digest.update(data)
        if not lines and self._digest.hexdigest() != self.dataset["sha256"]:
            raise sqlite3.DatabaseError("dataset content does not match its sha256")
        return data


def _load(value: str | None) -> Any:
    return None if value is None else json.loads(value)


def _canonical(name: str, value: Any) -> Any:
    return _load(value) if name == "config" else value


def _position(value: Any) -> dict[str, float | None]:
    if value is None:
        return {"x_m": None, "y_m": None, "z_m": None}
    value = fields(value, ("x_m", "y_m", "z_m"), ())
    for name, number in value.items():
        if number is None and name == "z_m":
            continue
        if isinstance(number, bool) or not isinstance(number, (int, float)) or abs(number) > 1e6:
            raise bad_request(f"position.{name} must be a number in meters")
    return value
