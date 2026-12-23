"""Convert A decisions to the existing dashboard SSE data objects, without transport."""

from __future__ import annotations

import json
from datetime import UTC, datetime
from uuid import NAMESPACE_URL, uuid5

from .pipeline import Frame
from .state_machine import AlertState

FEATURE_LABELS = {
    "mean_rssi_dbm": ("평균 신호 세기", "dBm"),
    "max_rssi_dbm": ("최대 신호 세기", "dBm"),
    "noise_floor_dbm": ("잡음 바닥", "dBm"),
    "occupancy_ratio": ("대역 점유율", "ratio"),
    "active_bin_ratio": ("활성 주파수 구간 비율", "ratio"),
    "spectral_entropy": ("스펙트럼 엔트로피", "ratio"),
    "burst_count": ("송신 구간 수", "count"),
    "mean_burst_ms": ("평균 송신 시간", "ms"),
    "rssi_delta_db": ("신호 세기 변화", "dB"),
}


def _utc(timestamp: datetime) -> str:
    return timestamp.astimezone(UTC).isoformat().replace("+00:00", "Z")


def _id(*parts: str) -> str:
    return str(uuid5(NAMESPACE_URL, json.dumps(parts)))


class DashboardEvents:
    """B owns persistent review_status. Supply current reviews when merging updates."""

    def __init__(self, model_version: str):
        self.version = model_version
        self.active: dict[tuple[str, str], dict] = {}

    def _message(self, session: str, kind: str, now: str, payload: dict) -> dict:
        identity = payload.get("event_id", payload.get("sensor_id"))
        return {
            "schema_version": "1.0",
            "type": kind,
            "emitted_at": now,
            "message_id": _id(self.version, session, kind, identity, payload["band_name"], now),
            "payload": payload,
        }

    def _close(
        self, key: tuple[str, str], now: str, reason: str, *, interrupted: bool = False
    ) -> dict:
        event = self.active.pop(key)
        end = event["updated_at"] if interrupted else now
        duration = (
            datetime.fromisoformat(end) - datetime.fromisoformat(event["started_at"])
        ).total_seconds()
        event = dict(
            event,
            status="RESOLVED",
            ended_at=end,
            updated_at=now,
            duration_seconds=duration,
            explanation=reason,
        )
        return self._message(key[0], "event_closed", now, event)

    def apply(self, frame: Frame) -> list[dict]:
        now = _utc(frame.timestamp)
        session = frame.session_id
        key = (session, frame.band_name)
        messages = []
        if frame.interrupted and key in self.active:
            messages.append(
                self._close(key, now, "관측이 끊겨 추적을 종료했습니다.", interrupted=True)
            )
        for window, transition in frame.updates:
            payload = {
                "sensor_id": window.sensor_id,
                "band_name": frame.band_name,
                "timestamp": now,
                "anomaly_score": window.score,
                "state": transition.current.name,
            }
            messages.append(self._message(session, "score_update", now, payload))

        fused = frame.fused
        if fused.state < AlertState.WATCH:
            if key in self.active:
                messages.append(self._close(key, now, "경고 단계가 WATCH 아래로 내려갔습니다."))
            return messages

        previous = self.active.get(key)
        start = previous["started_at"] if previous else now
        elapsed = (frame.timestamp - datetime.fromisoformat(start)).total_seconds()
        count = len(fused.sensor_ids)
        repeated = any(
            t.repeated and w.sensor_id in fused.sensor_ids for w, t in frame.updates
        ) or (previous is not None and "REPEATED_SIGNAL" in previous["reason_codes"])
        codes = ["REPEATED_SIGNAL" if repeated else "PERSISTENT_SIGNAL"]
        if fused.confidence.name == "HIGH":
            codes.append("MULTI_SENSOR_CORROBORATION")
        event = {
            "event_id": _id(session, frame.band_name, start),
            "status": "ACTIVE",
            "state": fused.state.name,
            "review_status": "UNREVIEWED",
            "started_at": start,
            "updated_at": now,
            "ended_at": None,
            "duration_seconds": elapsed,
            "anomaly_score": fused.max_score,
            "band_name": frame.band_name,
            "sensor_ids": list(fused.sensor_ids),
            "location_hint": None,
            "reason_codes": codes,
            "explanation": (
                f"{frame.band_name} 대역에서 20초 안에 비슷한 세기의 짧은 신호가 3회 이상 감지됐습니다."
                if repeated
                else f"센서 {count}개에서 {frame.band_name} 대역의 이상징후를 관찰 중입니다."
            ),
            "evidence": [
                {"label": "경고 단계 센서 수", "current": count, "baseline": None, "unit": "count"},
            ],
        }
        for window, _ in frame.updates:
            if window.sensor_id in fused.sensor_ids and window.feature_comparison:
                name, value, median = window.feature_comparison
                label, unit = FEATURE_LABELS[name]
                event["evidence"].append(
                    {
                        "label": f"{window.sensor_id} {label}",
                        "current": value,
                        "baseline": median,
                        "unit": unit,
                    }
                )
        self.active[key] = event
        messages.append(self._message(session, "event_upsert", now, event.copy()))
        return messages

    def finish(self, session_id: str) -> list[dict]:
        """Call on explicit session end only. EOF may just be a chunk boundary."""
        return [
            self._close(key, self.active[key]["updated_at"], "세션이 종료됐습니다.")
            for key in list(self.active)
            if key[0] == session_id
        ]
