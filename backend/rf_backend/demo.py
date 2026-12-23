"""모델 없이 계약 예시를 재생한다. 예시의 시각은 현재 시각에 맞춰 옮긴다."""

from __future__ import annotations

import asyncio
import re
from typing import Any

from .contract import iso, load_json, parse_time
from .service import Service

MESSAGES = ("stream.score-update.json", "stream.event-upsert.json", "stream.event-closed.json")
_TIME = re.compile(r"\d{4}-\d\d-\d\dT[\d:.]+Z")


def _shift(value: Any, offset: float) -> Any:
    if isinstance(value, dict):
        return {k: _shift(v, offset) for k, v in value.items()}
    if isinstance(value, list):
        return [_shift(v, offset) for v in value]
    if isinstance(value, str) and _TIME.fullmatch(value):
        return iso(parse_time(value) + offset)
    return value


async def play(service: Service, *, speed: float = 1.0) -> None:
    example = load_json("examples/snapshot.live.json")
    base = parse_time(example["generated_at"])
    offset = service.now() - base
    snapshot = _shift(example, offset)
    # 실제 시험으로 오해하지 않도록 계약에 있는 REPLAY 모드로 표시한다.
    snapshot["session"]["mode"] = "REPLAY"
    service.load_snapshot(snapshot)

    messages = sorted(
        (load_json(f"examples/{name}") for name in MESSAGES), key=lambda m: m["emitted_at"]
    )
    elapsed = 0.0
    for message in messages:
        due = parse_time(message["emitted_at"]) - base
        await asyncio.sleep((due - elapsed) / speed)
        elapsed = due
        service.ingest_message(_shift(message, offset))
