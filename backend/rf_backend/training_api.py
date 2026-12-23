"""학습용 DB의 내부 API. 모든 DB 작업을 전용 스레드에서 실행해 운영 경로와 분리한다."""

from __future__ import annotations

import asyncio
import logging
import os
import re
import sqlite3
import tempfile
import time
from collections.abc import AsyncIterator, Callable, Sequence
from concurrent.futures import ThreadPoolExecutor
from datetime import date, datetime, timedelta
from pathlib import Path
from typing import Any
from zoneinfo import ZoneInfo

from fastapi import APIRouter, Request
from fastapi.responses import JSONResponse, StreamingResponse

from .config import Settings
from .contract import ApiError, bad_request, iso, parse_json
from .service import Service
from .training import (
    LABEL_STATUSES,
    MAX_BATCH,
    Exporter,
    TrainingStore,
    backup,
    choice,
    normalize_filters,
)

log = logging.getLogger("rf_backend.training")
MAX_BODY = 8 * 1024 * 1024
MAX_PENDING = 32
QUERY_FILTERS = {
    "session_id": "session_ids", "sensor_id": "sensor_ids", "band_name": "band_names",
    "phase": "phases", "ground_truth": "ground_truths", "source": "sources",
}


class Lane:
    """스레드 하나와 연결 하나. 쓰기와 읽기가 각각 하나씩 사용한다."""

    def __init__(self, store: TrainingStore, name: str) -> None:
        self.store = store
        self._pool = ThreadPoolExecutor(1, thread_name_prefix=f"training-{name}")
        self._pending = 0

    async def run(self, job: Callable[[TrainingStore], Any]) -> Any:
        if self._pending >= MAX_PENDING:
            raise ApiError(503, "TRAINING_BUSY", "too many pending training requests")
        self._pending += 1
        try:
            future = self._pool.submit(self._guard, job)
        except RuntimeError:
            self._pending -= 1
            raise ApiError(503, "TRAINING_UNAVAILABLE", "shutting down") from None
        loop = asyncio.get_running_loop()

        def done(_: Any) -> None:
            # 요청이 취소되어도 실제 작업이 끝날 때까지 대기열에 포함한다.
            if not loop.is_closed():
                loop.call_soon_threadsafe(self._finished)

        future.add_done_callback(done)
        return await asyncio.wrap_future(future)

    def _finished(self) -> None:
        self._pending -= 1

    def _guard(self, job: Callable[[TrainingStore], Any]) -> Any:
        try:
            return job(self.store)
        except (sqlite3.Error, OSError) as exc:
            log.error("training database failed: %s", exc)
            self.store.close()  # 다음 요청에서 새로 연결한다.
            raise ApiError(503, "TRAINING_UNAVAILABLE", str(exc)) from exc

    def close(self) -> None:
        self.store.interrupt()
        self._pool.shutdown(wait=True, cancel_futures=True)
        self.store.close()


class Training:
    def __init__(self, settings: Settings) -> None:
        self._temporary = None
        path = settings.training_db_path
        if path == ":memory:":  # demo의 합성 데이터를 실제 학습용 DB에 섞지 않는다.
            self._temporary = tempfile.TemporaryDirectory(prefix="rf-training-")
            path = str(Path(self._temporary.name) / "demo.sqlite3")
        self.path = path
        free = settings.training_min_free_mb * 1024 * 1024
        self.writer = Lane(TrainingStore(path, min_free_bytes=free), "write")
        self.reader = Lane(TrainingStore(path), "read")

    def close(self) -> None:
        self.writer.close()
        self.reader.close()
        if self._temporary:
            self._temporary.cleanup()


async def _body(request: Request) -> bytes:
    data = bytearray()
    async for chunk in request.stream():
        data += chunk
        if len(data) > MAX_BODY:
            raise ApiError(413, "BODY_TOO_LARGE", f"send at most {MAX_BODY} bytes at once")
    return bytes(data)


def _json_lines(data: bytes) -> list[Any]:
    rows: list[Any] = []
    for number, line in enumerate(data.split(b"\n"), 1):
        if line.strip():
            try:
                rows.append(parse_json(line))
            except ApiError:
                rows.append(bad_request(f"line {number} is not valid JSON"))
    return rows


def _single(request: Request, name: str, default: str | None = None) -> str | None:
    values = request.query_params.getlist(name)
    if len(values) > 1:
        raise bad_request(f"{name} may appear only once")
    return values[0] if values else default


def _integer(request: Request, name: str, default: int, high: int) -> int:
    value = _single(request, name, str(default))
    if not re.fullmatch(r"[0-9]{1,18}", value) or int(value) > high:
        raise bad_request(f"{name} must be an integer from 0 to {high}")
    return int(value)


def _known(request: Request, *names: str) -> None:
    # 이름을 잘못 쓴 조건이 무시되면 전체 데이터가 반환되므로 거부한다.
    if unknown := set(request.query_params) - set(names):
        raise bad_request(f"unknown query parameters: {', '.join(sorted(unknown))[:200]}")


def _filters(request: Request, *extra: str) -> dict[str, Any]:
    _known(request, *QUERY_FILTERS, "start", "end", "date", "tz", *extra)
    raw: dict[str, Any] = {
        name: values for key, name in QUERY_FILTERS.items()
        if (values := request.query_params.getlist(key))
    }
    raw |= {k: v for k in ("start", "end") if (v := _single(request, k)) is not None}
    if (day := _single(request, "date")) is not None:
        if "start" in raw or "end" in raw:
            raise bad_request("use either date or start/end")
        try:
            zone, first = ZoneInfo(_single(request, "tz", "UTC")), date.fromisoformat(day)
            edges = [datetime(d.year, d.month, d.day, tzinfo=zone).timestamp()
                     for d in (first, first + timedelta(days=1))]
        except (ValueError, KeyError, OverflowError, OSError):
            raise bad_request("date must be YYYY-MM-DD and tz an IANA time zone") from None
        raw["start"], raw["end"] = map(iso, edges)
    elif _single(request, "tz") is not None:
        raise bad_request("tz is only used with date")
    return normalize_filters(raw)


def training_router(service: Service, training: Training, dependencies: Sequence[Any]) -> APIRouter:
    router = APIRouter(prefix="/internal/v1/training", dependencies=dependencies)
    write, read = training.writer.run, training.reader.run

    async def write_json(request: Request, method: Callable[[TrainingStore, Any], Any]) -> Any:
        data = await _body(request)
        return await write(lambda store: method(store, parse_json(data)))

    @router.get("/health")
    async def health() -> Any:
        return await read(TrainingStore.health)

    # --- C: 수집 데이터 ---------------------------------------------------

    @router.put("/sessions")
    async def put_session(request: Request) -> Any:
        return await write_json(request, TrainingStore.put_session)

    @router.get("/sessions")
    async def get_sessions(request: Request) -> Any:
        _known(request, "session_id")
        session_id = _single(request, "session_id")
        return {"sessions": await read(lambda store: store.sessions(session_id))}

    @router.put("/sensors")
    async def put_sensor(request: Request) -> Any:
        return await write_json(request, TrainingStore.put_sensor)

    @router.get("/sensors")
    async def get_sensors(request: Request) -> Any:
        _known(request, "session_id")
        session_id = _single(request, "session_id")
        return {"sensors": await read(lambda store: store.sensors(session_id))}

    @router.post("/windows")
    async def post_windows(request: Request) -> Any:
        """객체 하나는 실시간 입력, 배열이나 JSON Lines는 일괄 입력이다."""
        data = await _body(request)
        kind = request.headers.get("content-type", "").split(";")[0].strip().lower()
        lines = kind in ("application/x-ndjson", "application/jsonl", "application/x-jsonlines")

        def job(store: TrainingStore) -> Any:
            body = _json_lines(data) if lines else parse_json(data)
            rows = body if isinstance(body, list) else [body]
            if len(rows) > MAX_BATCH:
                raise bad_request(f"send at most {MAX_BATCH} windows at once")
            result = store.ingest(rows)
            for error in result["errors"]:
                status = error.pop("status")
                if not isinstance(body, list):
                    raise ApiError(status, error["code"], error["message"])
            if isinstance(body, list):
                return result
            return {"result": "accepted" if result["accepted"] else "duplicate"}

        return await write(job)

    @router.get("/windows")
    async def get_windows(request: Request) -> Any:
        filters = _filters(request, "after", "limit")
        after = _integer(request, "after", 0, 10**18 - 1)
        limit = max(1, _integer(request, "limit", 500, 1000))
        return await read(lambda store: store.windows(filters, after=after, limit=limit))

    @router.get("/stats")
    async def get_stats(request: Request) -> Any:
        filters = _filters(request, "stride_seconds")
        try:
            stride = float(_single(request, "stride_seconds", "1"))
        except ValueError:
            stride = 0
        if not 0 < stride <= 3600:
            raise bad_request("stride_seconds must be between 0 and 3600")
        return await read(lambda store: store.stats(filters, stride=stride))

    # --- 운영 이벤트 연결과 라벨 ------------------------------------------

    @router.get("/events/{event_id}/windows")
    async def get_event_windows(event_id: str, request: Request) -> Any:
        _known(request, "margin_seconds", "after", "limit")
        margin = _integer(request, "margin_seconds", 0, 3600)
        after = _integer(request, "after", 0, 10**18 - 1)
        limit = max(1, _integer(request, "limit", 500, 1000))
        found = service.stored_event(event_id)
        if found is None:
            raise ApiError(404, "EVENT_NOT_FOUND", "Requested event does not exist")
        session_id, event = found
        start = datetime.fromisoformat(event["started_at"]).timestamp() - margin
        end = datetime.fromisoformat(event["ended_at"] or event["updated_at"]).timestamp() + margin
        filters = normalize_filters({
            "session_ids": [session_id], "sensor_ids": event["sensor_ids"],
            "band_names": [event["band_name"]],
            # 끝 시각은 제외되므로 저장 단위인 1ms를 더해 마지막 윈도우를 포함한다.
            "start": iso(start), "end": iso(end + 0.001),
        })
        result = await read(lambda store: store.windows(filters, after=after, limit=limit))
        return {"event": event, "session_id": session_id, **result}

    @router.post("/candidates/sync")
    async def sync_candidates() -> Any:
        events = service.reviewed_events()
        return await write(lambda store: store.sync_candidates(events))

    @router.get("/labels")
    async def get_labels(request: Request) -> Any:
        _known(request, "status", "session_id", "after", "limit")
        status, session_id = _single(request, "status"), _single(request, "session_id")
        if status is not None:
            choice(status, "status", LABEL_STATUSES)
        after = _integer(request, "after", 0, 10**18 - 1)
        limit = max(1, _integer(request, "limit", 500, 1000))
        labels = await read(lambda store: store.labels(
            status=status, session_id=session_id, after=after, limit=limit))
        return {"labels": labels, "next": labels[-1]["label_id"] if len(labels) == limit else None}

    @router.post("/labels", status_code=201)
    async def post_label(request: Request) -> Any:
        return await write_json(request, TrainingStore.add_label)

    @router.post("/labels/{label_id}/decision")
    async def post_decision(label_id: str, request: Request) -> Any:
        if not re.fullmatch(r"[0-9]{1,18}", label_id):
            raise ApiError(404, "LABEL_NOT_FOUND", "label does not exist")
        return await write_json(
            request, lambda store, body: store.decide_label(int(label_id), body))

    # --- A: 데이터셋 ------------------------------------------------------

    @router.post("/datasets")
    async def post_dataset(request: Request) -> JSONResponse:
        result = await write_json(request, TrainingStore.create_dataset)
        return JSONResponse(result, 201 if result["result"] == "created" else 200)

    @router.get("/datasets")
    async def get_datasets(request: Request) -> Any:
        _known(request, "name")
        name = _single(request, "name")
        return {"datasets": await read(lambda store: store.datasets(name))}

    async def find(name: str, version: str) -> dict[str, Any]:
        if not re.fullmatch(r"[0-9]{1,9}", version):
            raise ApiError(404, "DATASET_NOT_FOUND", "dataset version does not exist")
        return await read(lambda store: store.dataset(name, int(version)))

    @router.get("/datasets/{name}/{version}")
    async def get_dataset(name: str, version: str) -> Any:
        return await find(name, version)

    @router.get("/datasets/{name}/{version}/export")
    async def export_dataset(name: str, version: str) -> StreamingResponse:
        dataset = await find(name, version)
        exporter = Exporter(dataset)
        first = await read(exporter.next)  # 응답을 시작하기 전에 읽기 오류를 확인한다.

        async def pages() -> AsyncIterator[bytes]:
            data = first
            while data:
                yield data
                data = await read(exporter.next)

        return StreamingResponse(pages(), media_type="application/x-ndjson", headers={
            "Content-Disposition": f'attachment; filename="{name}-v{version}.jsonl"',
            "X-Dataset-SHA256": dataset["sha256"],
            "X-Dataset-Samples": str(dataset["sample_count"]),
        })

    @router.post("/backup", status_code=201)
    async def post_backup() -> Any:
        stamp = f"{time.strftime('%Y%m%d-%H%M%S')}-{time.time_ns() % 1000000:06d}"
        target = str(Path(training.path).parent / "backups" / f"rf_training-{stamp}.sqlite3")

        def job(store: TrainingStore) -> dict[str, Any]:
            store.health()
            backup(store.path, target)
            return {"file": Path(target).name, "size_bytes": os.path.getsize(target)}

        return await read(job)

    return router
