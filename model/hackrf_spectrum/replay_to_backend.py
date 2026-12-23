"""Replay a real measured HackRF Pro v2 session into B's live/replay dashboard API.

Connects Stage 1 (HackRF Pro p95+occupancy ML + channel cueing) directly to B's
`/internal/v1/session`, `/internal/v1/predictions`, and `/internal/v1/messages`
endpoints so D's supervisor app and web dashboard display real alerts and channel
hints (`ch6` / `FHSS`) in real time.

Usage:
    # Terminal 1: start B backend in model mode
    RF_EVENT_SOURCE=model RF_DB_PATH=artifacts/hackrf-demo.db python -m rf_backend --port 8000

    # Terminal 2: replay measured corner active hotspot into B
    python model/hackrf_spectrum/replay_to_backend.py \
        model/hackrf_spectrum/measured_v2/hackrf_20261223T173951Z-60fb4e_corner-active-01_2.4g_active_hotspot.zip \
        --url http://127.0.0.1:8000 --interval 0.5 --end-session
"""

from __future__ import annotations

import argparse
import json
import os
import time
from collections import Counter
from datetime import UTC, datetime
from pathlib import Path
from typing import Any
from uuid import NAMESPACE_URL, uuid5

import httpx
import numpy as np

from hackrf_cue_model import (
    CHANNEL_MASKS,
    CueResult,
    LoadedSpectrumSession,
    SpectralCueDetector,
    load_zip_file,
)

MODEL_VERSION = "rf-hackrf-v2-p95-occ-ml"
SNAPSHOT_PATH = "/api/v1/dashboard/snapshot"
SESSION_PATH = "/internal/v1/session"
PREDICTIONS_PATH = "/internal/v1/predictions"
MESSAGES_PATH = "/internal/v1/messages"


def _utc_iso(raw_ts: str) -> str:
    dt = datetime.fromisoformat(raw_ts).astimezone(UTC)
    return dt.isoformat().replace("+00:00", "Z")


def _stable_id(*parts: str) -> str:
    return str(uuid5(NAMESPACE_URL, json.dumps(parts)))


def _display_score(raw_score: float, threshold: float) -> float:
    """Monotone [0, 1] display score where raw_score == threshold maps to 0.5."""
    s = max(0.0, float(raw_score))
    t = max(1e-6, float(threshold))
    return round(min(1.0, s / (s + t)), 4)


def _request(client: httpx.Client, method: str, path: str, body: Any = None) -> httpx.Response:
    for attempt in range(4):
        try:
            resp = client.request(method, path, json=body)
        except httpx.TransportError as exc:
            if attempt == 3:
                raise RuntimeError(f"{path}: {exc}") from exc
        else:
            if resp.is_success:
                return resp
            if resp.status_code not in (408, 429, 500, 502, 503, 504) or attempt == 3:
                raise RuntimeError(f"{path}: HTTP {resp.status_code} {resp.text[:600]}")
        time.sleep(0.2 * (2**attempt))
    raise AssertionError("unreachable")


def _ensure_session(
    client: httpx.Client,
    session_id: str,
    display_name: str,
    started_at: str,
    mode: str,
) -> dict[str, Any]:
    snap_resp = _request(client, "GET", SNAPSHOT_PATH)
    source = snap_resp.headers.get("X-RF-Event-Source")
    if source is not None and source != "model":
        raise ValueError(f"B backend must run with RF_EVENT_SOURCE=model (got {source!r})")
    current = snap_resp.json().get("session")
    if current and current["session_id"] == session_id:
        if current["status"] == "FINISHED":
            raise ValueError(f"Session {session_id} is already FINISHED on B")
        if current["status"] == "RUNNING":
            return current
    elif current and current["status"] != "FINISHED":
        raise ValueError(f"Another session is currently active on B: {current['session_id']}")

    session = {
        "session_id": session_id,
        "display_name": display_name,
        "mode": mode,
        "status": "RUNNING",
        "started_at": started_at,
    }
    _request(client, "PUT", SESSION_PATH, {"session": session})
    return session


def _build_evidence(
    row: dict[str, Any],
    cue: CueResult,
    base_p95: np.ndarray | None,
    base_occ: np.ndarray | None,
) -> list[dict[str, Any]]:
    evidence: list[dict[str, Any]] = [
        {
            "label": f"유력 채널(ch{cue.top_channel}) 추론 확률",
            "current": round(cue.top_channel_prob, 3),
            "baseline": round(1.0 / 13.0, 3),
            "unit": "ratio",
        },
        {
            "label": "HackRF 다변량 이상 점수",
            "current": round(cue.score, 2),
            "baseline": round(cue.threshold, 2),
            "unit": "score",
        },
    ]
    mask = CHANNEL_MASKS[cue.top_channel]
    if base_p95 is not None and "p95_relative_db" in row:
        cur_p95 = float(np.mean(np.asarray(row["p95_relative_db"])[mask]))
        ref_p95 = float(np.mean(base_p95[mask]))
        evidence.append(
            {
                "label": f"ch{cue.top_channel} 95백분위 전력(p95)",
                "current": round(cur_p95, 2),
                "baseline": round(ref_p95, 2),
                "unit": "dB",
            }
        )
    if base_occ is not None and "occupancy_6db" in row:
        cur_occ = float(np.mean(np.asarray(row["occupancy_6db"])[mask]))
        ref_occ = float(np.mean(base_occ[mask]))
        evidence.append(
            {
                "label": f"ch{cue.top_channel} +6dB 점유율",
                "current": round(cur_occ, 4),
                "baseline": round(ref_occ, 4),
                "unit": "ratio",
            }
        )
    return evidence


def replay_session_to_backend(
    client: httpx.Client,
    session: LoadedSpectrumSession,
    *,
    baseline_windows: int = 8,
    sensor_id: str = "hackrf-pro-01",
    band_name: str = "2.4GHz",
    mode: str = "REPLAY",
    interval: float = 0.0,
    end_session: bool = True,
    session_id_override: str | None = None,
) -> dict[str, Any]:
    """Fit baseline on initial OFF windows and stream remaining windows into B."""
    off_rows = [r for r in session.rows if r["phase"] == "HOTSPOT_OFF"]
    if len(off_rows) < baseline_windows:
        raise ValueError(f"Need at least {baseline_windows} OFF windows, got {len(off_rows)}")

    fit_off = off_rows[:baseline_windows]
    stream_rows = session.rows[baseline_windows:]
    if not stream_rows:
        raise ValueError("No post-baseline windows left to replay")

    det = SpectralCueDetector(use_v2_features=session.has_v2_features)
    det.fit_baseline(fit_off)
    base_p95 = det._base_p95
    base_occ = det._base_occ

    sid = session_id_override or f"{session.zone_id}-{session.rows[0]['session_id']}"
    first_ts = _utc_iso(stream_rows[0]["timestamp"])
    active_session = _ensure_session(client, sid, f"HackRF {session.zone_id}", first_ts, mode)

    totals: Counter[str] = Counter()
    active_event: dict[str, Any] | None = None
    eval_off_alerts = 0
    eval_on_alerts = 0
    cue_channels_on_alert: list[int] = []
    signal_classes_on_alert: list[str] = []

    for idx, row in enumerate(stream_rows):
        if interval > 0 and idx > 0:
            time.sleep(interval)
        cue = det.score_window(row)
        now = _utc_iso(row["timestamp"])
        disp_score = _display_score(cue.score, cue.threshold)

        if cue.is_alert:
            rf_state = "ALERT"
            if row["phase"] == "HOTSPOT_OFF":
                eval_off_alerts += 1
            else:
                eval_on_alerts += 1
            cue_channels_on_alert.append(cue.top_channel)
            signal_classes_on_alert.append(cue.signal_class)
        elif cue.score > cue.threshold:
            rf_state = "OBSERVE"
        else:
            rf_state = "NORMAL"

        pred_batch = [
            {
                "sensor_id": sensor_id,
                "band_name": band_name,
                "timestamp": now,
                "anomaly_score": disp_score,
                "state": rf_state,
                "model_version": MODEL_VERSION,
            }
        ]
        counts = _request(client, "POST", PREDICTIONS_PATH, pred_batch).json()
        totals["predictions"] += 1
        totals.update(counts)

        if rf_state == "ALERT":
            started_at = active_event["started_at"] if active_event else now
            duration_s = (
                datetime.fromisoformat(now) - datetime.fromisoformat(started_at)
            ).total_seconds()
            if cue.signal_class == "WIDEBAND_FHSS_CANDIDATE":
                codes = ["PERSISTENT_SIGNAL", "WIDEBAND_FHSS"]
                explanation = (
                    f"{band_name} 광대역 호핑(FHSS/연결된 블루투스 패턴) 지속 이상 감지 "
                    f"(비-Wi-Fi 빈 +{cue.fhss_quiet_peak_db:.1f} dB) — 감독관 현장 확인 권장"
                )
            else:
                codes = ["PERSISTENT_SIGNAL", "OCCUPANCY_INCREASE"]
                explanation = (
                    f"{band_name} ch{cue.top_channel} (확률 {cue.top_channel_prob * 100:.0f}%) "
                    f"지속 이상 활동 감지 — E 휴대 채널 락온({cue.esp32_command}) 및 근방 확인 권장"
                )
            event_payload = {
                "event_id": _stable_id(sid, band_name, started_at),
                "status": "ACTIVE",
                "state": "ALERT",
                "review_status": "UNREVIEWED",
                "started_at": started_at,
                "updated_at": now,
                "ended_at": None,
                "duration_seconds": duration_s,
                "anomaly_score": disp_score,
                "band_name": band_name,
                "sensor_ids": [sensor_id],
                "location_hint": (
                    f"2.4GHz ch{cue.top_channel} ({cue.top_channel_prob * 100:.0f}%)"
                    if cue.signal_class == "NARROWBAND_WIFI_CANDIDATE"
                    else "2.4GHz 광대역 FHSS"
                ),
                "reason_codes": codes,
                "explanation": explanation,
                "evidence": _build_evidence(row, cue, base_p95, base_occ),
            }
            msg = {
                "schema_version": "1.0",
                "type": "event_upsert",
                "emitted_at": now,
                "message_id": _stable_id(MODEL_VERSION, sid, "event_upsert", event_payload["event_id"], now),
                "payload": event_payload,
            }
            res = _request(client, "POST", MESSAGES_PATH, msg).json()
            totals["event_upsert"] += 1
            totals[res.get("result", "ok")] += 1
            active_event = event_payload
        elif active_event is not None:
            closed = dict(
                active_event,
                status="RESOLVED",
                ended_at=now,
                updated_at=now,
                duration_seconds=(
                    datetime.fromisoformat(now) - datetime.fromisoformat(active_event["started_at"])
                ).total_seconds(),
                explanation="이상 신호가 기준선 아래로 내려가 추적을 종료했습니다.",
            )
            msg = {
                "schema_version": "1.0",
                "type": "event_closed",
                "emitted_at": now,
                "message_id": _stable_id(MODEL_VERSION, sid, "event_closed", closed["event_id"], now),
                "payload": closed,
            }
            res = _request(client, "POST", MESSAGES_PATH, msg).json()
            totals["event_closed"] += 1
            totals[res.get("result", "ok")] += 1
            active_event = None

    if end_session:
        if active_event is not None:
            end_ts = active_event["updated_at"]
            closed = dict(
                active_event,
                status="RESOLVED",
                ended_at=end_ts,
                updated_at=end_ts,
                duration_seconds=(
                    datetime.fromisoformat(end_ts) - datetime.fromisoformat(active_event["started_at"])
                ).total_seconds(),
                explanation="세션이 종료됐습니다.",
            )
            msg = {
                "schema_version": "1.0",
                "type": "event_closed",
                "emitted_at": end_ts,
                "message_id": _stable_id(MODEL_VERSION, sid, "event_closed_finish", closed["event_id"], end_ts),
                "payload": closed,
            }
            _request(client, "POST", MESSAGES_PATH, msg)
            totals["event_closed"] += 1
            active_event = None

        finished = dict(active_session, status="FINISHED")
        _request(client, "PUT", SESSION_PATH, {"session": finished})
        active_session = finished

    return {
        "session_id": sid,
        "zone_id": session.zone_id,
        "scenario": session.scenario,
        "status": active_session["status"],
        "threshold": round(det.threshold, 3),
        "streamed_windows": len(stream_rows),
        "eval_off_alerts": eval_off_alerts,
        "eval_on_alerts": eval_on_alerts,
        "cue_channels_on_alert": cue_channels_on_alert,
        "signal_classes_on_alert": signal_classes_on_alert,
        "counts": dict(totals),
    }


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description="Replay HackRF Pro v2 ZIP into B backend")
    parser.add_argument("archive", type=Path, help="Path to hackrf_*.zip session archive")
    parser.add_argument("--url", required=True, help="B backend base URL (e.g. http://127.0.0.1:8000)")
    parser.add_argument("--baseline-windows", type=int, default=8, help="Leading OFF windows for baseline (default 8)")
    parser.add_argument("--sensor-id", default="hackrf-pro-01", help="Sensor ID reported to B")
    parser.add_argument("--interval", type=float, default=0.5, help="Delay between replayed windows in seconds")
    parser.add_argument("--mode", choices=["REPLAY", "LIVE"], default="REPLAY", help="Session mode on B")
    parser.add_argument("--end-session", action="store_true", help="Close active events and mark session FINISHED")
    parser.add_argument("--session-id", help="Optional custom session_id override")
    args = parser.parse_args(argv)

    session = load_zip_file(args.archive)
    token = os.getenv("RF_INGEST_TOKEN")
    headers = {"Authorization": f"Bearer {token}"} if token else {}
    with httpx.Client(base_url=args.url, headers=headers, trust_env=False, timeout=5.0) as client:
        summary = replay_session_to_backend(
            client,
            session,
            baseline_windows=args.baseline_windows,
            sensor_id=args.sensor_id,
            mode=args.mode,
            interval=args.interval,
            end_session=args.end_session,
            session_id_override=args.session_id,
        )
    print(json.dumps(summary, ensure_ascii=False, indent=2))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
