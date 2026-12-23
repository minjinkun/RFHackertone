"""Live HackRF Pro spectrum anomaly & channel cueing streamer to B backend.

Connects Stage 1 (Fixed HackRF Pro running `hackrf_sweep`) directly to B backend
(`/internal/v1/session`, `/internal/v1/predictions`, `/internal/v1/messages`) in
real time. When an anomaly is detected, B broadcasts `event_upsert` via SSE to
D's Android proctor app, which automatically switches the USB-attached ESP32-S3
between 2.4GHz Wi-Fi hotspot (`B0`) and BLE (`B1`) and highlights the estimated
Wi-Fi channel.

Usage:
    # Live baseline (first 6 windows) then continuous monitoring:
    python model/hackrf_spectrum/live_to_backend.py --url http://192.168.0.10:8000

    # Instant start using a previously recorded normal baseline ZIP:
    python model/hackrf_spectrum/live_to_backend.py --url http://192.168.0.10:8000 \
        --baseline-zip model/hackrf_spectrum/measured_v2/hackrf_20261223T173951Z-60fb4e_corner-active-01_2.4g_active_hotspot.zip
"""

from __future__ import annotations

import argparse
import json
import os
import secrets
import shutil
import sys
import time
from collections import Counter
from datetime import UTC, datetime
from pathlib import Path
from typing import Any

import httpx
import numpy as np

THIS_DIR = Path(__file__).resolve().parent
REPO_ROOT = THIS_DIR.parents[1]
COLLECTOR_DIR = THIS_DIR / "collector"
DEFAULT_CONFIG_PATH = THIS_DIR / "hackrf_live_config.json"
AUTH_LOGIN_PATH = "/api/v1/auth/login"
if str(THIS_DIR) not in sys.path:
    sys.path.insert(0, str(THIS_DIR))
if str(COLLECTOR_DIR) not in sys.path:
    sys.path.insert(0, str(COLLECTOR_DIR))

import measure_hackrf  # noqa: E402
from hackrf_cue_model import CueResult, SpectralCueDetector, load_zip_file  # noqa: E402
from measure_hackrf import BAND_BY_NAME, SweepStream  # noqa: E402
from replay_to_backend import (  # noqa: E402
    MESSAGES_PATH,
    MODEL_VERSION,
    PREDICTIONS_PATH,
    SESSION_PATH,
    SNAPSHOT_PATH,
    _build_evidence,
    _display_score,
    _request,
    _stable_id,
    _utc_iso,
)


def find_hackrf_sweep(explicit: Path | None = None) -> Path:
    """Locate hackrf_sweep(.exe) across CLI arg, env, repo, PATH, and Windows RF_Measure."""
    candidates: list[Path] = []
    if explicit is not None:
        candidates.append(explicit)
    if env_path := os.getenv("RF_HACKRF_SWEEP"):
        candidates.append(Path(env_path))
    candidates.append(COLLECTOR_DIR / "bin" / "hackrf_sweep.exe")
    candidates.append(COLLECTOR_DIR / "bin" / "hackrf_sweep")
    for name in ("hackrf_sweep.exe", "hackrf_sweep"):
        found = shutil.which(name)
        if found:
            candidates.append(Path(found))
    candidates.append(Path.home() / "Downloads" / "RF_Measure" / "bin" / "hackrf_sweep.exe")
    candidates.append(Path("C:/Users/dongj/Downloads/RF_Measure/bin/hackrf_sweep.exe"))
    for path in candidates:
        if path.is_file():
            return path
    searched = ", ".join(str(p) for p in candidates)
    raise FileNotFoundError(
        "hackrf_sweep 실행 파일을 찾지 못했습니다. "
        f"--sweep-bin 또는 RF_HACKRF_SWEEP를 지정하세요. (탐색 경로: {searched})"
    )


def default_server_url_from_repo() -> str | None:
    """Read team built-in server address if app/mobile/src/main/assets/server.txt exists."""
    server_txt = REPO_ROOT / "app" / "mobile" / "src" / "main" / "assets" / "server.txt"
    if not server_txt.is_file():
        return None
    raw = server_txt.read_text(encoding="utf-8").strip()
    if not raw:
        return None
    return raw if raw.startswith(("http://", "https://")) else f"http://{raw}"


def load_saved_config(path: Path = DEFAULT_CONFIG_PATH) -> dict[str, Any]:
    if not path.is_file():
        return {}
    try:
        data = json.loads(path.read_text(encoding="utf-8"))
        return data if isinstance(data, dict) else {}
    except (OSError, ValueError):
        return {}


def save_config(values: dict[str, Any], path: Path = DEFAULT_CONFIG_PATH) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(json.dumps(values, indent=2, ensure_ascii=False) + "\n", encoding="utf-8")


def login_with_credentials(
    base_url: str,
    username: str,
    password: str,
    *,
    timeout: float = 5.0,
) -> str:
    """Authenticate against B backend /api/v1/auth/login and return a Bearer token."""
    with httpx.Client(base_url=base_url, trust_env=False, timeout=timeout) as client:
        resp = _request(client, "POST", AUTH_LOGIN_PATH, {"username": username, "password": password})
        data = resp.json()
        token = data.get("token") if isinstance(data, dict) else None
        if not token:
            raise RuntimeError("서버에서 인증 토큰을 발급받지 못했습니다.")
        return str(token)


def _location_hint_for(cue: CueResult, band_name: str) -> str:
    if cue.signal_class == "WIDEBAND_FHSS_CANDIDATE":
        return f"{band_name} 광대역 FHSS"
    return f"{band_name} ch{cue.top_channel} ({cue.top_channel_prob * 100:.0f}%)"


class BackendCuePublisher:
    """Push scored HackRF spectrum windows into B backend so supervisor devices receive live cues."""

    def __init__(
        self,
        client: httpx.Client,
        *,
        session_id: str,
        display_name: str,
        sensor_id: str = "hackrf-pro-01",
        band_name: str = "2.4GHz",
        mode: str = "LIVE",
        allow_derive: bool = True,
    ) -> None:
        self.client = client
        self.session_id = session_id
        self.display_name = display_name
        self.sensor_id = sensor_id
        self.band_name = band_name
        self.mode = mode
        self.allow_derive = allow_derive
        self.event_source: str = "model"
        self.active_session: dict[str, Any] | None = None
        self.active_event: dict[str, Any] | None = None
        self.totals: Counter[str] = Counter()

    def ensure_started(self, started_at: str) -> None:
        if self.active_session is not None:
            return
        snap_resp = _request(self.client, "GET", SNAPSHOT_PATH)
        source = snap_resp.headers.get("X-RF-Event-Source") or "model"
        if source != "model" and not self.allow_derive:
            raise ValueError(f"B backend must run with RF_EVENT_SOURCE=model (got {source!r})")
        self.event_source = source
        if source != "model":
            print(
                f"[주의] 메인 서버가 RF_EVENT_SOURCE={source} 모드입니다. "
                "예측 점수만 전송해 서버가 이벤트를 파생합니다. "
                "(채널/FHSS 상세 힌트까지 보내려면 서버에 RF_EVENT_SOURCE=model 설정 권장)",
                flush=True,
            )

        current = snap_resp.json().get("session")
        if current and current["session_id"] == self.session_id:
            if current["status"] == "FINISHED" or current["mode"] != self.mode:
                raise ValueError(f"Session {self.session_id} is already FINISHED or mode mismatch")
            if current["status"] == "RUNNING":
                self.active_session = current
                return
        elif current and current["status"] != "FINISHED":
            # Reuse an already running session on a shared main server if session_id was not forced.
            self.session_id = current["session_id"]
            self.active_session = current
            return

        session = {
            "session_id": self.session_id,
            "display_name": self.display_name,
            "mode": self.mode,
            "status": "RUNNING",
            "started_at": started_at,
        }
        _request(
            self.client,
            "PUT",
            SESSION_PATH,
            {
                "session": session,
                "sensors": [
                    {
                        "sensor_id": self.sensor_id,
                        "display_name": "HackRF Pro",
                        "location": "2.4GHz 스펙트럼 감시",
                    }
                ],
            },
        )
        self.active_session = session

    def publish_window(
        self,
        row: dict[str, Any],
        cue: CueResult,
        *,
        base_p95: np.ndarray | None = None,
        base_occ: np.ndarray | None = None,
    ) -> str:
        now = _utc_iso(str(row["timestamp"]))
        self.ensure_started(now)
        disp_score = _display_score(cue.score, cue.threshold)

        alert_now = cue.is_alert or cue.signal_class == "WIDEBAND_FHSS_CANDIDATE"
        if alert_now:
            rf_state = "ALERT"
        elif cue.score > cue.threshold:
            rf_state = "OBSERVE"
        else:
            rf_state = "NORMAL"

        pred_band = (
            "BLE"
            if self.event_source != "model" and cue.signal_class == "WIDEBAND_FHSS_CANDIDATE"
            else self.band_name
        )
        pred_batch = [
            {
                "sensor_id": self.sensor_id,
                "band_name": pred_band,
                "timestamp": now,
                "anomaly_score": disp_score,
                "state": rf_state,
                "model_version": MODEL_VERSION,
            }
        ]
        counts = _request(self.client, "POST", PREDICTIONS_PATH, pred_batch).json()
        self.totals["predictions"] += 1
        self.totals.update(counts)

        if self.event_source != "model":
            return rf_state

        if rf_state == "ALERT":
            started_at = self.active_event["started_at"] if self.active_event else now
            duration_s = max(
                0.0,
                (datetime.fromisoformat(now) - datetime.fromisoformat(started_at)).total_seconds(),
            )
            if cue.signal_class == "WIDEBAND_FHSS_CANDIDATE":
                codes = ["PERSISTENT_SIGNAL", "WIDEBAND_FHSS"]
                explanation = (
                    f"{self.band_name} 광대역 호핑(FHSS/블루투스 패턴) 지속 이상 감지 "
                    f"(비-Wi-Fi 빈 +{cue.fhss_quiet_peak_db:.1f} dB) — ESP32 블루투스(BLE) 대역 확인 권장"
                )
            else:
                codes = ["PERSISTENT_SIGNAL", "OCCUPANCY_INCREASE"]
                explanation = (
                    f"{self.band_name} ch{cue.top_channel} (확률 {cue.top_channel_prob * 100:.0f}%) "
                    f"지속 이상 활동 감지 — ESP32 2.4GHz 핫스팟 대역 근방 추적 권장"
                )
            event_payload = {
                "event_id": _stable_id(self.session_id, self.band_name, started_at),
                "status": "ACTIVE",
                "state": "ALERT",
                "review_status": "UNREVIEWED",
                "started_at": started_at,
                "updated_at": now,
                "ended_at": None,
                "duration_seconds": duration_s,
                "anomaly_score": disp_score,
                "band_name": self.band_name,
                "sensor_ids": [self.sensor_id],
                "location_hint": _location_hint_for(cue, self.band_name),
                "reason_codes": codes,
                "explanation": explanation,
                "evidence": _build_evidence(row, cue, base_p95, base_occ),
            }
            msg = {
                "schema_version": "1.0",
                "type": "event_upsert",
                "emitted_at": now,
                "message_id": _stable_id(
                    MODEL_VERSION, self.session_id, "event_upsert", event_payload["event_id"], now
                ),
                "payload": event_payload,
            }
            res = _request(self.client, "POST", MESSAGES_PATH, msg).json()
            self.totals["event_upsert"] += 1
            self.totals[res.get("result", "ok")] += 1
            self.active_event = event_payload
        elif self.active_event is not None:
            self._close_active_event(now, "이상 신호가 기준선 아래로 내려가 추적을 종료했습니다.")

        return rf_state

    def _close_active_event(self, end_ts: str, reason: str, tag: str = "event_closed") -> None:
        if self.active_event is None:
            return
        closed = dict(
            self.active_event,
            status="RESOLVED",
            ended_at=end_ts,
            updated_at=end_ts,
            duration_seconds=max(
                0.0,
                (
                    datetime.fromisoformat(end_ts)
                    - datetime.fromisoformat(self.active_event["started_at"])
                ).total_seconds(),
            ),
            explanation=reason,
        )
        msg = {
            "schema_version": "1.0",
            "type": "event_closed",
            "emitted_at": end_ts,
            "message_id": _stable_id(
                MODEL_VERSION, self.session_id, tag, closed["event_id"], end_ts
            ),
            "payload": closed,
        }
        res = _request(self.client, "POST", MESSAGES_PATH, msg).json()
        self.totals["event_closed"] += 1
        self.totals[res.get("result", "ok")] += 1
        self.active_event = None

    def finish(self) -> dict[str, Any]:
        if self.active_event is not None:
            self._close_active_event(
                self.active_event["updated_at"],
                "세션이 종료됐습니다.",
                tag="event_closed_finish",
            )
        if self.active_session is not None:
            finished = dict(self.active_session, status="FINISHED")
            _request(self.client, "PUT", SESSION_PATH, {"session": finished})
            self.active_session = finished
        return {
            "session_id": self.session_id,
            "status": self.active_session["status"] if self.active_session else "IDLE",
            "counts": dict(self.totals),
        }


def run_live_stream(args: argparse.Namespace) -> dict[str, Any]:
    sweep_path = find_hackrf_sweep(getattr(args, "sweep_bin", None))
    measure_hackrf.SWEEP = sweep_path
    print(f"[HackRF 도구 확인] {sweep_path}", flush=True)
    preset = BAND_BY_NAME["2.4g"]
    det = SpectralCueDetector(use_v2_features=True)
    baseline_rows: list[dict[str, Any]] = []

    if args.baseline_zip is not None:
        loaded = load_zip_file(args.baseline_zip)
        off_rows = [r for r in loaded.rows if r["phase"] == "HOTSPOT_OFF"]
        if len(off_rows) < 4:
            raise ValueError(f"Baseline ZIP needs at least 4 HOTSPOT_OFF windows, got {len(off_rows)}")
        det.fit_baseline(off_rows[: args.baseline_windows] if len(off_rows) >= args.baseline_windows else off_rows)
        print(
            f"[기준선 로드 완료] {args.baseline_zip.name} ({min(len(off_rows), args.baseline_windows)}창, "
            f"임계값={det.threshold:.2f}) — 즉시 실시간 감시를 시작합니다.",
            flush=True,
        )

    sid = args.session_id or f"hackrf-live-{datetime.now(UTC).strftime('%Y%m%dT%H%M%SZ')}-{secrets.token_hex(3)}"
    token = getattr(args, "token", None) or os.getenv("RF_INGEST_TOKEN")
    headers = {"Authorization": f"Bearer {token}"} if token else {}

    with httpx.Client(base_url=args.url, headers=headers, trust_env=False, timeout=5.0) as client:
        publisher = BackendCuePublisher(
            client,
            session_id=sid,
            display_name=args.display_name or f"HackRF 실시간 ({args.zone})",
            sensor_id=args.sensor_id,
            band_name="2.4GHz",
            mode="LIVE",
            allow_derive=True,
        )
        wid = 0
        summary: dict[str, Any] = {"session_id": sid, "counts": {}}
        try:
            with SweepStream(preset, args.lna, args.vga, args.amp) as stream:
                start = time.monotonic()
                while args.max_windows <= 0 or wid < args.max_windows:
                    end = start + (wid + 1) * args.window
                    band = stream.collect_until(end)
                    ts = datetime.now(UTC).isoformat().replace("+00:00", "Z")
                    row = {
                        "timestamp": ts,
                        "session_id": sid,
                        "zone_id": args.zone,
                        "phase": "LIVE",
                        "window_id": wid,
                        "window_seconds": args.window,
                        **band,
                    }
                    wid += 1

                    if not det._fitted:
                        baseline_rows.append(row)
                        print(
                            f"[기준선 학습 {len(baseline_rows)}/{args.baseline_windows}] "
                            f"{band['batches']}묶음 수집 완료",
                            flush=True,
                        )
                        if len(baseline_rows) >= args.baseline_windows:
                            det.fit_baseline(baseline_rows)
                            print(
                                f"[기준선 확정] 임계값={det.threshold:.2f} — 실시간 이상 탐지 및 "
                                f"감독관 단말(ESP32) 큐잉 시작! (서버: {args.url})",
                                flush=True,
                            )
                        continue

                    cue = det.score_window(row)
                    rf_state = publisher.publish_window(
                        row, cue, base_p95=det._base_p95, base_occ=det._base_occ
                    )
                    hint = _location_hint_for(cue, "2.4GHz")
                    band_hint = (
                        "BLE(B1)"
                        if cue.signal_class == "WIDEBAND_FHSS_CANDIDATE"
                        else f"Wi-Fi(B0, ch{cue.top_channel})"
                    )
                    print(
                        f"[{rf_state:7s}] win={wid:3d} | score={cue.score:5.2f}/{cue.threshold:.2f} | "
                        f"class={cue.signal_class} | {hint} -> 단말 제안: {band_hint}",
                        flush=True,
                    )
        except KeyboardInterrupt:
            print("\n실시간 감시를 종료합니다.", flush=True)
        finally:
            summary = (
                publisher.finish()
                if args.end_session
                else {"session_id": sid, "counts": dict(publisher.totals)}
            )
    return summary


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(
        description="Live HackRF Pro anomaly detector streaming band/channel cues to B backend"
    )
    parser.add_argument("--url", help="B backend base URL (loaded from saved config if omitted)")
    parser.add_argument("--token", help="Optional ingest Bearer token (or RF_INGEST_TOKEN env)")
    parser.add_argument("--username", help="Optional login username (or RF_AUTH_USERNAME env)")
    parser.add_argument("--password", help="Optional login password (or RF_AUTH_PASSWORD env)")
    parser.add_argument("--config", type=Path, default=DEFAULT_CONFIG_PATH, help="Saved JSON config path")
    parser.add_argument("--sweep-bin", type=Path, help="Explicit path to hackrf_sweep(.exe)")
    parser.add_argument("--zone", default=None, help="Classroom or sensor zone name")
    parser.add_argument("--sensor-id", default=None, help="Sensor ID reported to B")
    parser.add_argument("--display-name", help="Optional session display name on dashboard")
    parser.add_argument("--session-id", help="Optional custom session_id")
    parser.add_argument("--window", type=int, default=None, help="Window length in seconds (default 10)")
    parser.add_argument("--baseline-windows", type=int, default=None, help="Initial normal windows for baseline (default 6)")
    parser.add_argument("--baseline-zip", type=Path, help="Optional measured_v2 ZIP to load baseline immediately")
    parser.add_argument("--lna", type=int, default=None, help="LNA gain dB (default 24)")
    parser.add_argument("--vga", type=int, default=None, help="VGA gain dB (default 24)")
    parser.add_argument("--amp", action="store_true", help="Enable internal +14dB RF amp")
    parser.add_argument("--max-windows", type=int, default=0, help="Stop after N windows (0 = run until Ctrl+C)")
    parser.add_argument("--end-session", action="store_true", help="Mark session FINISHED when stopped")
    args = parser.parse_args(argv)

    saved = load_saved_config(args.config)
    args.url = args.url or saved.get("server_url") or default_server_url_from_repo()
    if not args.url:
        parser.error("--url is required (or save server_url via start_demo.py)")
    args.token = args.token or saved.get("ingest_token") or os.getenv("RF_INGEST_TOKEN")
    username = args.username or saved.get("username") or os.getenv("RF_AUTH_USERNAME")
    password = args.password if args.password is not None else os.getenv("RF_AUTH_PASSWORD")
    if not args.token and username and password:
        args.token = login_with_credentials(args.url, str(username), str(password))
        print(f"[서버 로그인 완료] 계정={username}", flush=True)
    args.zone = args.zone or saved.get("zone") or "classroom"
    args.sensor_id = args.sensor_id or saved.get("sensor_id") or "hackrf-pro-01"
    args.window = args.window if args.window is not None else int(saved.get("window", 10))
    args.baseline_windows = (
        args.baseline_windows
        if args.baseline_windows is not None
        else int(saved.get("baseline_windows", 6))
    )
    args.lna = args.lna if args.lna is not None else int(saved.get("lna", 24))
    args.vga = args.vga if args.vga is not None else int(saved.get("vga", 24))
    if not args.amp and saved.get("amp"):
        args.amp = True
    if args.baseline_zip is None and saved.get("baseline_zip"):
        candidate = Path(saved["baseline_zip"])
        if candidate.is_file():
            args.baseline_zip = candidate

    summary = run_live_stream(args)
    print(json.dumps(summary, ensure_ascii=False, indent=2))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
