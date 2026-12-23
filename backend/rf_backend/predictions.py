"""A의 `rf-model score` 출력 한 줄을 검증하는 어댑터."""

from __future__ import annotations

import math
from dataclasses import dataclass
from typing import Any

from .contract import STATES, bad_request, iso, parse_time

FEATURE_LABELS = {
    "mean_rssi_dbm": "평균 신호 세기",
    "max_rssi_dbm": "최대 신호 세기",
    "noise_floor_dbm": "잡음 바닥",
    "occupancy_ratio": "대역 점유율",
    "active_bin_ratio": "활성 주파수 비율",
    "spectral_entropy": "스펙트럼 엔트로피",
    "burst_count": "버스트 횟수",
    "mean_burst_ms": "버스트 길이",
    "rssi_delta_db": "신호 세기 변화",
}


@dataclass(frozen=True, slots=True)
class Prediction:
    timestamp: str
    sensor_id: str
    band_name: str
    anomaly_score: float | None
    state: str
    features: tuple[str, ...] = ()
    model_version: str | None = None

    @property
    def point(self) -> dict[str, Any]:
        return {
            "sensor_id": self.sensor_id,
            "band_name": self.band_name,
            "timestamp": self.timestamp,
            "anomaly_score": self.anomaly_score,
            "state": self.state,
        }


def _text(raw: dict[str, Any], field: str) -> str:
    value = raw.get(field)
    if not isinstance(value, str) or not value.strip():
        raise bad_request(f"{field} must be a non-empty string")
    return value


def parse_prediction(raw: Any) -> Prediction:
    """임계값은 해석하지 않고 A가 정한 점수와 상태를 그대로 옮긴다."""
    if not isinstance(raw, dict):
        raise bad_request("prediction must be an object")
    if "anomaly_score" not in raw:
        raise bad_request("anomaly_score is required; use null when it was not measured")
    score = raw["anomaly_score"]
    if score is not None:
        if isinstance(score, bool) or not isinstance(score, (int, float)):
            raise bad_request("anomaly_score must be a number or null")
        if not math.isfinite(score) or not 0 <= score <= 1:
            raise bad_request("anomaly_score must be between 0 and 1")
    state = raw.get("state")
    if state not in STATES:
        raise bad_request(f"state must be one of {', '.join(STATES)}")
    features = raw.get("strongest_features") or []
    if not isinstance(features, list) or not all(isinstance(f, str) and f for f in features):
        raise bad_request("strongest_features must be a list of names")
    version = raw.get("model_version")
    return Prediction(
        timestamp=iso(parse_time(raw.get("timestamp"))),
        sensor_id=_text(raw, "sensor_id"),
        band_name=_text(raw, "band_name"),
        anomaly_score=score,
        state=state,
        features=tuple(dict.fromkeys(features)),
        model_version=None if version is None else _text(raw, "model_version"),
    )
