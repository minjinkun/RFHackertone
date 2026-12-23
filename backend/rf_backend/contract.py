"""contracts/의 JSON Schema를 원본으로 사용하는 검증과 시간 변환."""

from __future__ import annotations

import json
import math
from datetime import UTC, datetime
from typing import Any

from jsonschema import Draft202012Validator
from jsonschema.exceptions import best_match

from .config import REPO_ROOT

CONTRACTS = REPO_ROOT / "contracts"
SCHEMA_VERSION = "1.0"
STATES = ("NORMAL", "OBSERVE", "WATCH", "ALERT")
MESSAGE_DEFS = {
    "system_status": "systemStatusMessage",
    "sensor_status": "sensorStatusMessage",
    "score_update": "scoreUpdateMessage",
    "event_upsert": "eventUpsertMessage",
    "event_closed": "eventClosedMessage",
    "heartbeat": "heartbeatMessage",
    "error": "errorMessage",
}


class ApiError(Exception):
    def __init__(self, status: int, code: str, message: str) -> None:
        super().__init__(message)
        self.status, self.code, self.message = status, code, message


def bad_request(message: str) -> ApiError:
    return ApiError(400, "INVALID_REQUEST", message)


def load_json(name: str) -> dict[str, Any]:
    return json.loads((CONTRACTS / name).read_text(encoding="utf-8"))


def _validator(schema: dict[str, Any]) -> Draft202012Validator:
    return Draft202012Validator(schema, format_checker=Draft202012Validator.FORMAT_CHECKER)


_stream = load_json("dashboard.stream-message.schema.json")
SNAPSHOT = _validator(load_json("dashboard.snapshot.schema.json"))
REVIEW_REQUEST = _validator(load_json("dashboard.review-request.schema.json"))
REVIEW_RESPONSE = _validator(load_json("dashboard.review-response.schema.json"))
LOCATION_OBSERVATION = _validator(load_json("location.observation.schema.json"))
LOCATION_ESTIMATE = _validator(load_json("location.estimate.schema.json"))
FEATURE_WINDOW = _validator(load_json("model.feature-window.schema.json"))
# type에 맞는 정의만 검사해야 oneOf보다 오류 원인이 분명하다.
MESSAGES = {
    kind: _validator({"$defs": _stream["$defs"], "$ref": f"#/$defs/{name}"})
    for kind, name in MESSAGE_DEFS.items()
}


def parse_json(data: bytes) -> Any:
    """표준 JSON만 받는다. NaN, Infinity와 표현 범위를 넘는 수는 거부한다."""
    def reject(value: str) -> None:
        raise ValueError(value)

    def finite(value: str) -> float:
        number = float(value)
        if not math.isfinite(number):
            reject(value)
        return number

    try:
        return json.loads(data, parse_constant=reject, parse_float=finite)
    except (ValueError, RecursionError):
        raise bad_request("body must be valid JSON") from None


def check(validator: Draft202012Validator, data: Any, name: str) -> Any:
    error = best_match(validator.iter_errors(data))
    if error is not None:
        path = "/".join(map(str, error.absolute_path)) or "(root)"
        raise bad_request(f"{name} {path}: {error.message[:300]}")
    return data


def check_message(data: Any) -> dict[str, Any]:
    kind = data.get("type") if isinstance(data, dict) else None
    if not isinstance(kind, str) or kind not in MESSAGES:
        raise bad_request(f"unknown message type: {str(kind)[:80]}")
    return check(MESSAGES[kind], data, kind)


def parse_time(value: Any, name: str = "timestamp") -> float:
    """시간대가 있는 ISO 8601 문자열을 epoch 초로 바꾼다."""
    try:
        parsed = datetime.fromisoformat(value)
        if parsed.tzinfo is None:
            raise ValueError
        return parsed.timestamp()
    except (TypeError, ValueError, OverflowError):
        raise bad_request(f"{name} must be ISO 8601 with a timezone") from None


def iso(epoch: float) -> str:
    """길이가 고정된 UTC 표기. 문자열 순서와 시간 순서가 일치한다."""
    millis = round(epoch * 1000)
    moment = datetime.fromtimestamp(millis // 1000, UTC)
    return f"{moment:%Y-%m-%dT%H:%M:%S}.{millis % 1000:03d}Z"


def normalize_time(value: str | None, name: str) -> str | None:
    return None if value is None else iso(parse_time(value, name))
