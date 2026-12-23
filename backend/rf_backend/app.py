"""REST와 SSE 경로. 계약에 없는 입력용 경로는 /internal/v1 아래에 둔다."""

from __future__ import annotations

import asyncio
import logging
import re
import secrets
import sqlite3
from collections.abc import AsyncIterator
from contextlib import asynccontextmanager, suppress
from pathlib import Path
from typing import Any

import uvicorn
from fastapi import Depends, FastAPI, Request
from fastapi.middleware.cors import CORSMiddleware
from fastapi.responses import FileResponse, JSONResponse, Response, StreamingResponse
from fastapi.staticfiles import StaticFiles
from starlette.exceptions import HTTPException

from . import demo
from .config import REPO_ROOT, Settings
from .contract import (
    SCHEMA_VERSION,
    SNAPSHOT,
    ApiError,
    bad_request,
    check,
    check_message,
    iso,
    parse_json,
)
from .predictions import parse_prediction
from .service import Service, dumps
from .training_api import Training, training_router

log = logging.getLogger("rf_backend")
MAX_BATCH = 5000
MAX_ROOM_BYTES = 1_000_000
SENSOR_FIELDS = {"sensor_id", "display_name", "location"}


def sse(kind: str, data: str, message_id: str | None = None) -> str:
    prefix = f"id: {message_id}\n" if message_id else ""
    return f"{prefix}event: {kind}\ndata: {data}\n\n"


async def stream(service: Service, last_event_id: str | None) -> AsyncIterator[str]:
    generation = service.generation
    position, gap = service.resume_from(last_event_id)

    def transient(kind: str, payload: dict[str, Any]) -> str:
        # 기록하지 않는 메시지에는 SSE id를 붙이지 않아 Last-Event-ID가 유지된다.
        message = service.envelope(kind, payload, f"live-{secrets.token_hex(8)}")
        return sse(kind, dumps(check_message(message)))

    def heartbeat() -> str:
        return transient("heartbeat", {"server_time": iso(service.now())})

    yield heartbeat()
    if gap:
        yield transient("error", {
            "code": "RESYNC_REQUIRED",
            "message": "놓친 메시지를 재전송할 수 없어 전체 상태를 다시 받아야 합니다.",
            "recoverable": True,
        })
    while service.generation == generation:
        # 조회 전에 신호를 확보해야 조회와 대기 사이의 변경을 놓치지 않는다.
        changed = service.change_signal()
        if position < service.log_start():
            return  # 너무 느린 연결은 끊어서 snapshot부터 다시 받게 한다.
        rows = service.messages_after(position)
        for seq, kind, doc in rows:
            position = seq
            yield sse(kind, doc, service.message_id(seq))
        if rows:
            continue
        try:
            await asyncio.wait_for(changed.wait(), service.settings.heartbeat_s)
        except TimeoutError:
            yield heartbeat()


async def location_stream(service: Service, last_event_id: str | None) -> AsyncIterator[str]:
    generation = service.generation
    store = service.location
    position, rows = store.resume_from(last_event_id)
    # 계약에 위치 스트림의 heartbeat가 없으므로 클라이언트가 무시하는 SSE 주석을 보낸다.
    yield ": keep-alive\n\n"
    for seq, doc in rows:
        yield sse("location_estimate", doc, store.message_id(seq))
    while service.generation == generation:
        changed = service.change_signal("location")
        rows = store.after(position)
        for seq, doc in rows:
            position = seq
            yield sse("location_estimate", doc, store.message_id(seq))
        if rows:
            continue
        try:
            await asyncio.wait_for(changed.wait(), service.settings.heartbeat_s)
        except TimeoutError:
            yield ": keep-alive\n\n"


async def read_json(request: Request) -> Any:
    return parse_json(await request.body())


def create_app(settings: Settings | None = None, service: Service | None = None) -> FastAPI:
    settings = settings or Settings.from_env()
    service = service or Service(settings)
    training = Training(settings)
    tasks: dict[str, asyncio.Task[None]] = {}

    async def watch_health() -> None:
        while True:
            await asyncio.sleep(1)
            try:
                service.tick()
            except Exception:
                log.exception("health check failed")

    def start_demo() -> None:
        if "demo" in tasks:
            tasks["demo"].cancel()
        tasks["demo"] = asyncio.create_task(demo.play(service))

    @asynccontextmanager
    async def lifespan(_: FastAPI) -> AsyncIterator[None]:
        if settings.demo:
            start_demo()
            await asyncio.sleep(0)  # 첫 요청 전에 예시 snapshot을 채운다.
        else:
            tasks["health"] = asyncio.create_task(watch_health())
        yield
        for task in tasks.values():
            task.cancel()
            with suppress(asyncio.CancelledError):
                await task
        service.close()
        training.close()

    app = FastAPI(title="RF supervisor backend", version="0.1.0", lifespan=lifespan)
    app.state.service = service
    if settings.cors_origins:
        app.add_middleware(
            CORSMiddleware,
            allow_origins=list(settings.cors_origins),
            allow_methods=["GET", "POST", "PUT"],
            allow_headers=["Authorization", "Content-Type", "Idempotency-Key", "Last-Event-ID"],
        )

    def failure(
        status: int, code: str, message: str, exc: Exception | None = None
    ) -> JSONResponse:
        request_id = f"req-{secrets.token_hex(4)}"
        if status >= 500:
            log.error("%s %s", request_id, message, exc_info=exc)
            message = "The service is temporarily unavailable"
        body = {"error": {"code": code, "message": message, "request_id": request_id}}
        return JSONResponse(body, status)

    @app.exception_handler(ApiError)
    async def on_api_error(_: Request, exc: ApiError) -> JSONResponse:
        return failure(exc.status, exc.code, exc.message)

    @app.exception_handler(HTTPException)
    async def on_http_error(_: Request, exc: HTTPException) -> JSONResponse:
        code = "NOT_FOUND" if exc.status_code == 404 else "INVALID_REQUEST"
        return failure(exc.status_code, code, str(exc.detail))

    @app.exception_handler(sqlite3.Error)
    async def on_db_error(_: Request, exc: sqlite3.Error) -> JSONResponse:
        return failure(503, "SERVICE_UNAVAILABLE", str(exc), exc)

    @app.exception_handler(Exception)
    async def on_error(_: Request, exc: Exception) -> JSONResponse:
        return failure(500, "SERVICE_UNAVAILABLE", str(exc), exc)

    # --- 인증 (ID/PW 기반 서버 토큰 발급) ---------------------------------

    @app.post("/api/v1/auth/login")
    async def post_login(request: Request) -> JSONResponse:
        return JSONResponse(service.auth.login(await read_json(request)))

    @app.get("/api/v1/auth/me")
    async def get_me(request: Request) -> JSONResponse:
        user = service.auth.authenticate(request.headers.get("authorization"))
        if user is None:
            raise ApiError(401, "UNAUTHORIZED", "로그인이 필요합니다.")
        return JSONResponse({"username": user["username"], "role": user["role"]})

    @app.post("/api/v1/auth/logout")
    async def post_logout(request: Request) -> JSONResponse:
        service.auth.logout(request.headers.get("authorization"))
        return JSONResponse({"result": "logged_out"})

    # --- 계약 API ---------------------------------------------------------

    @app.get("/api/v1/dashboard/snapshot")
    async def get_snapshot(request: Request) -> Response:
        etag = f'"snapshot-{service.epoch}-{service.log_end()}"'
        headers = {
            "ETag": etag,
            "Cache-Control": "no-cache",
            # A가 이벤트를 보내기 전에 서버의 모드를 확인한다.
            "X-RF-Event-Source": settings.event_source,
        }
        if request.headers.get("if-none-match") == etag:
            return Response(status_code=304, headers=headers)
        return JSONResponse(service.snapshot(), headers=headers)

    @app.get("/api/v1/dashboard/stream")
    async def get_stream(request: Request) -> StreamingResponse:
        return StreamingResponse(
            stream(service, request.headers.get("last-event-id")),
            media_type="text/event-stream",
            headers={"Cache-Control": "no-cache", "X-Accel-Buffering": "no"},
        )

    @app.post("/api/v1/events/{event_id}/review")
    async def post_review(event_id: str, request: Request) -> JSONResponse:
        body = await read_json(request)
        user = service.auth.authenticate(request.headers.get("authorization"))
        return JSONResponse(
            service.review(
                event_id,
                body,
                request.headers.get("idempotency-key"),
                reviewed_by=user["username"] if user else None,
            )
        )

    @app.get("/api/v1/events/{event_id}/location")
    async def get_location(event_id: str) -> JSONResponse:
        return JSONResponse(
            service.location.current(event_id), headers={"Cache-Control": "no-cache"}
        )

    @app.get("/api/v1/location/stream")
    async def get_location_stream(request: Request) -> StreamingResponse:
        return StreamingResponse(
            location_stream(service, request.headers.get("last-event-id")),
            media_type="text/event-stream",
            headers={"Cache-Control": "no-cache", "X-Accel-Buffering": "no"},
        )

    # 감독관의 휴대폰이 직접 부르므로 리뷰와 같이 인증이 없다.
    @app.get("/api/v1/rooms")
    async def get_rooms() -> JSONResponse:
        return JSONResponse(service.rooms.all(), headers={"Cache-Control": "no-cache"})

    @app.put("/api/v1/rooms")
    async def put_room(request: Request) -> JSONResponse:
        body = await request.body()
        if len(body) > MAX_ROOM_BYTES:
            raise ApiError(413, "INVALID_REQUEST", f"send at most {MAX_ROOM_BYTES} bytes")
        return JSONResponse(service.rooms.save(parse_json(body)))

    # --- 입력용 내부 API --------------------------------------------------

    async def authorize(request: Request) -> None:
        auth_header = request.headers.get("authorization")
        if auth_header:
            user = service.auth.authenticate(auth_header)
            if user is not None and user["role"] in ("ADMIN", "SENSOR"):
                return
            if settings.ingest_token:
                expected = f"Bearer {settings.ingest_token}".encode()
                if secrets.compare_digest(auth_header.encode(), expected):
                    return
            raise ApiError(401, "UNAUTHORIZED", "a valid login or ingest token is required")
        if settings.ingest_token:
            raise ApiError(401, "UNAUTHORIZED", "a valid ingest token is required")
        if request.client is None or request.client.host not in ("127.0.0.1", "::1"):
            raise ApiError(403, "FORBIDDEN", "login via /api/v1/auth/login or set RF_INGEST_TOKEN")

    internal = [Depends(authorize)]

    @app.put("/internal/v1/session", dependencies=internal)
    async def put_session(request: Request) -> dict[str, str]:
        body = await read_json(request)
        if not isinstance(body, dict) or not isinstance(body.get("session"), dict):
            raise bad_request("session is required")
        sensors = body.get("sensors", [])
        if not isinstance(sensors, list) or not all(
            isinstance(s, dict) and set(s) == SENSOR_FIELDS for s in sensors
        ):
            raise bad_request("each sensor needs sensor_id, display_name and location")
        # snapshot 스키마로 검사하면 별도의 규칙을 중복해서 만들지 않아도 된다.
        now = iso(service.now())
        blank = {"status": "OFFLINE", "last_seen_at": None, "bands": []}
        check(SNAPSHOT, {
            "schema_version": SCHEMA_VERSION,
            "generated_at": now,
            "system": {"status": "OFFLINE", "overall_state": "NORMAL", "last_update_at": now},
            "session": body["session"],
            "model": {"status": "OFFLINE", "version": None, "last_inference_at": None},
            "summary": {
                "online_sensor_count": 0,
                "total_sensor_count": len(sensors),
                "active_event_count": 0,
            },
            "sensors": [{**s, **blank} for s in sensors],
            "score_history": [],
            "active_events": [],
            "recent_events": [],
        }, "session")
        service.set_session(body["session"], sensors)
        return {"result": "applied"}

    @app.post("/internal/v1/predictions", dependencies=internal)
    async def post_predictions(request: Request) -> dict[str, int]:
        body = await read_json(request)
        records = body if isinstance(body, list) else [body]
        if len(records) > MAX_BATCH:
            raise bad_request(f"send at most {MAX_BATCH} predictions at once")
        return service.ingest_predictions([parse_prediction(r) for r in records])

    @app.post("/internal/v1/messages", dependencies=internal)
    async def post_message(request: Request) -> dict[str, str]:
        return {"result": service.ingest_message(await read_json(request))}

    # 계약 경로지만 데이터를 넣는 요청이므로 내부 API와 같은 권한을 요구한다.
    @app.post("/api/v1/location/observations", dependencies=internal, status_code=202)
    async def post_observation(request: Request) -> dict[str, str]:
        return {"result": service.location.observe(await read_json(request))}

    @app.get("/internal/v1/location/observations", dependencies=internal)
    async def get_observations(request: Request) -> dict[str, Any]:
        after = request.query_params.get("after", "0")
        if not re.fullmatch(r"[0-9]{1,18}", after):
            raise bad_request("after must be a non-negative integer")
        return service.location.observations_after(int(after))

    @app.post("/internal/v1/location/estimates", dependencies=internal)
    async def post_estimate(request: Request) -> dict[str, str]:
        return {"result": service.location.ingest(await read_json(request))}

    app.include_router(training_router(service, training, internal))

    if settings.demo:
        @app.post("/internal/v1/demo/restart", dependencies=internal)
        async def restart_demo() -> dict[str, str]:
            start_demo()
            return {"result": "applied"}

    dashboard_dist = Path(settings.dashboard_dir) if settings.dashboard_dir else (REPO_ROOT / "dashboard" / "dist")
    index_html = dashboard_dist / "index.html"
    if index_html.is_file():
        assets_dir = dashboard_dist / "assets"
        if assets_dir.is_dir():
            app.mount("/assets", StaticFiles(directory=str(assets_dir)), name="dashboard-assets")

        @app.get("/", include_in_schema=False)
        async def get_dashboard_index() -> FileResponse:
            return FileResponse(index_html)

    return app


class Server(uvicorn.Server):
    """종료할 때 SSE 연결을 먼저 닫는 서버. 닫지 않으면 종료가 제한 시간까지 지연된다."""

    def __init__(self, app: FastAPI, **options: Any) -> None:
        super().__init__(uvicorn.Config(app, timeout_graceful_shutdown=2, **options))
        self._service: Service = app.state.service

    async def shutdown(self, sockets: list[Any] | None = None) -> None:
        self._service.end_streams()
        await super().shutdown(sockets)
