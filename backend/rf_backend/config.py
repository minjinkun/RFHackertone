"""환경 변수로 바꿀 수 있는 서버 설정."""

from __future__ import annotations

import os
from dataclasses import dataclass
from pathlib import Path

REPO_ROOT = Path(__file__).resolve().parents[2]


@dataclass(frozen=True, slots=True)
class Settings:
    db_path: str = str(REPO_ROOT / "backend" / "data" / "rf.sqlite3")
    # AI 학습용 DB. 운영 DB와 다른 파일이어야 한다.
    training_db_path: str = str(REPO_ROOT / "backend" / "data" / "rf_training.sqlite3")
    # 남은 디스크 공간이 이보다 적으면 학습 데이터 저장을 멈춰 운영 DB의 공간을 남긴다.
    training_min_free_mb: int = 512
    demo: bool = False
    # derive: A의 상태(state)가 NORMAL을 벗어난 구간을 이벤트로 기록한다.
    # model: A가 보내는 event_upsert, event_closed만 기록한다.
    event_source: str = "derive"
    ingest_token: str | None = None
    dashboard_dir: str | None = None
    cors_origins: tuple[str, ...] = ()
    heartbeat_s: float = 5.0
    # 이 시간 동안 센서 데이터가 없으면 STALE, OFFLINE으로 바꾼다.
    sensor_stale_s: float = 5.0
    sensor_offline_s: float = 30.0
    model_offline_s: float = 15.0
    # 위치 결과가 이 시간 동안 없으면 LOST로 알린다.
    location_lost_s: float = 5.0
    # 상태가 그대로여도 마지막 수신 시각을 이 간격으로 알린다.
    status_refresh_s: float = 5.0
    history_points: int = 300
    recent_events: int = 100
    log_messages: int = 10_000

    def __post_init__(self) -> None:
        if self.event_source not in ("derive", "model"):
            raise ValueError("RF_EVENT_SOURCE must be 'derive' or 'model'")
        paths = [Path(p) for p in (self.db_path, self.training_db_path) if p != ":memory:"]
        if len(paths) == 2 and (
            paths[0].resolve() == paths[1].resolve()
            or all(p.exists() for p in paths) and paths[0].samefile(paths[1])
        ):
            raise ValueError("RF_TRAINING_DB_PATH must differ from RF_DB_PATH")

    @classmethod
    def from_env(cls, *, demo: bool = False) -> Settings:
        env = os.environ
        origins = env.get("RF_CORS_ORIGINS", "")
        return cls(
            db_path=":memory:" if demo else env.get("RF_DB_PATH", cls().db_path),
            training_db_path=":memory:" if demo else (
                env.get("RF_TRAINING_DB_PATH") or cls().training_db_path),
            training_min_free_mb=int(env.get("RF_TRAINING_MIN_FREE_MB", "512")),
            demo=demo,
            event_source="model" if demo else env.get("RF_EVENT_SOURCE", "derive"),
            ingest_token=env.get("RF_INGEST_TOKEN") or None,
            dashboard_dir=env.get("RF_DASHBOARD_DIR") or None,
            cors_origins=tuple(o.strip() for o in origins.split(",") if o.strip()),
            sensor_stale_s=float(env.get("RF_SENSOR_STALE_S", "5")),
            sensor_offline_s=float(env.get("RF_SENSOR_OFFLINE_S", "30")),
            model_offline_s=float(env.get("RF_MODEL_OFFLINE_S", "15")),
            location_lost_s=float(env.get("RF_LOCATION_LOST_S", "5")),
        )
