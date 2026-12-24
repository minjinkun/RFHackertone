"""Native Windows desktop dashboard (Tkinter / PyInstaller PE-ready) for HackRF Pro.

Shares each 10 s sweep between anomaly detection and Wi-Fi room classification.
Outside alerts stay on the monitor. The backend forwards inside alerts and
independent FHSS cues to the supervisor Android phone (USB ESP32-S3).

Zero external HTTP dependencies (uses Python stdlib `urllib.request`) so it runs
directly on Windows Python 3.13 (`numpy`, `scikit-learn`, `tkinter`) and bundles
cleanly into a single standalone Windows PE executable (`RFHackertone_Monitor.exe`).
"""

from __future__ import annotations

import argparse
import contextlib
import json
import os
import queue
import secrets
import shutil
import sys
import threading
import time
import urllib.error
import urllib.request
from collections import Counter
from concurrent.futures import ThreadPoolExecutor
from dataclasses import dataclass
from datetime import UTC, datetime
from pathlib import Path
from typing import Any
from uuid import NAMESPACE_URL, uuid5

import numpy as np

THIS_DIR = Path(__file__).resolve().parent
BUNDLE_DIR = Path(getattr(sys, "_MEIPASS", THIS_DIR))
APP_DIR = Path(sys.executable).resolve().parent if getattr(sys, "frozen", False) else THIS_DIR
REPO_ROOT = THIS_DIR.parents[1] if len(THIS_DIR.parents) >= 2 else THIS_DIR
COLLECTOR_DIR = THIS_DIR / "collector"

for extra in (THIS_DIR, COLLECTOR_DIR, BUNDLE_DIR, BUNDLE_DIR / "collector"):
    if extra.is_dir() and str(extra) not in sys.path:
        sys.path.insert(0, str(extra))
if not getattr(sys, "frozen", False) and str(REPO_ROOT / "src") not in sys.path:
    sys.path.insert(0, str(REPO_ROOT / "src"))

import measure_hackrf  # noqa: E402
from hackrf_cue_model import (  # noqa: E402
    CHANNEL_MASKS,
    CueResult,
    SpectralCueDetector,
    load_zip_file,
)
from measure_hackrf import BAND_BY_NAME, SweepStream, kill_stale_hackrf_sweep  # noqa: E402

from rfhackertone.location.hackrf import RoomBoundary, Side  # noqa: E402

MODEL_VERSION = "rf-hackrf-v2-p95-occ-ml"
SNAPSHOT_PATH = "/api/v1/dashboard/snapshot"
AUTH_LOGIN_PATH = "/api/v1/auth/login"
AUTH_ME_PATH = "/api/v1/auth/me"
AUTH_LOGOUT_PATH = "/api/v1/auth/logout"
SESSION_PATH = "/internal/v1/session"
PREDICTIONS_PATH = "/internal/v1/predictions"
MESSAGES_PATH = "/internal/v1/messages"


def normalize_url(raw: str) -> str:
    cleaned = raw.strip().rstrip("/")
    if not cleaned:
        return ""
    return cleaned if cleaned.startswith(("http://", "https://")) else f"http://{cleaned}"


def _utc_iso(raw_ts: str | None = None) -> str:
    if raw_ts is None:
        return datetime.now(UTC).isoformat().replace("+00:00", "Z")
    return datetime.fromisoformat(raw_ts).astimezone(UTC).isoformat().replace("+00:00", "Z")


def _stable_id(*parts: str) -> str:
    return str(uuid5(NAMESPACE_URL, json.dumps(parts)))


def _display_score(raw_score: float, threshold: float) -> float:
    s = max(0.0, float(raw_score))
    t = max(1e-6, float(threshold))
    return round(min(1.0, s / (s + t)), 4)


def _read_server_txt(path: Path) -> tuple[str | None, str | None]:
    """Read optional local/bundled server.txt (line 1: URL, optional line 2: token)."""
    if not path.is_file():
        return None, None
    lines = [ln.strip() for ln in path.read_text(encoding="utf-8-sig").splitlines() if ln.strip() and not ln.strip().startswith("#")]
    if not lines:
        return None, None
    url = normalize_url(lines[0])
    token = lines[1] if len(lines) >= 2 else None
    return (url or None), token


@dataclass
class RuntimeConfig:
    server_url: str = "http://127.0.0.1:8000"
    ingest_token: str = ""
    username: str = ""
    zone: str = "classroom"
    sensor_id: str = "hackrf-pro-01"
    window_s: int = 10
    baseline_windows: int = 12
    lna_db: int = 24
    vga_db: int = 24
    amp: bool = False
    autostart: bool = False
    block_outside: bool = False


def load_runtime_config(
    *,
    config_path: Path | None = None,
    server_txt_paths: list[Path] | None = None,
) -> RuntimeConfig:
    cfg = RuntimeConfig()
    candidates = server_txt_paths or [
        APP_DIR / "server.txt",
        BUNDLE_DIR / "server.txt",
        THIS_DIR / "server.txt",
        REPO_ROOT / "app" / "mobile" / "src" / "main" / "assets" / "server.txt",
    ]
    for path in candidates:
        url, token = _read_server_txt(path)
        if url:
            cfg.server_url = url
            if token:
                cfg.ingest_token = token
            break

    if env_url := os.getenv("RF_SERVER_URL"):
        cfg.server_url = normalize_url(env_url)
    if env_tok := os.getenv("RF_INGEST_TOKEN"):
        cfg.ingest_token = env_tok

    cfg_file = config_path or (APP_DIR / "hackrf_live_config.json")
    if cfg_file.is_file():
        try:
            saved = json.loads(cfg_file.read_text(encoding="utf-8"))
        except (OSError, ValueError):
            saved = {}
        if isinstance(saved, dict):
            if saved.get("server_url"):
                cfg.server_url = normalize_url(str(saved["server_url"]))
            if saved.get("ingest_token"):
                cfg.ingest_token = str(saved["ingest_token"])
            if saved.get("username"):
                cfg.username = str(saved["username"])
            if saved.get("zone"):
                cfg.zone = str(saved["zone"])
            if saved.get("sensor_id"):
                cfg.sensor_id = str(saved["sensor_id"])
            if saved.get("window"):
                cfg.window_s = max(2, int(saved["window"]))
            if saved.get("baseline_windows"):
                cfg.baseline_windows = max(4, int(saved["baseline_windows"]))
            if saved.get("lna") is not None:
                cfg.lna_db = int(saved["lna"])
            if saved.get("vga") is not None:
                cfg.vga_db = int(saved["vga"])
            cfg.amp = bool(saved.get("amp", cfg.amp))
            cfg.autostart = bool(saved.get("autostart", cfg.autostart))
            cfg.block_outside = bool(saved.get("block_outside", cfg.block_outside))
    return cfg


def save_runtime_config(cfg: RuntimeConfig, config_path: Path | None = None) -> None:
    target = config_path or (APP_DIR / "hackrf_live_config.json")
    target.parent.mkdir(parents=True, exist_ok=True)
    payload = {
        "server_url": cfg.server_url,
        "ingest_token": cfg.ingest_token,
        "username": cfg.username,
        "zone": cfg.zone,
        "sensor_id": cfg.sensor_id,
        "window": cfg.window_s,
        "baseline_windows": cfg.baseline_windows,
        "lna": cfg.lna_db,
        "vga": cfg.vga_db,
        "amp": cfg.amp,
        "autostart": cfg.autostart,
        "block_outside": cfg.block_outside,
    }
    target.write_text(json.dumps(payload, indent=2, ensure_ascii=False) + "\n", encoding="utf-8")


def find_hackrf_sweep(explicit: Path | None = None) -> Path | None:
    candidates: list[Path] = []
    if explicit is not None:
        candidates.append(explicit)
    if env_path := os.getenv("RF_HACKRF_SWEEP"):
        candidates.append(Path(env_path))
    for root in (BUNDLE_DIR, APP_DIR, THIS_DIR, COLLECTOR_DIR):
        candidates.append(root / "bin" / "hackrf_sweep.exe")
        candidates.append(root / "bin" / "hackrf_sweep")
    candidates.extend(Path(found) for name in ("hackrf_sweep.exe", "hackrf_sweep") if (found := shutil.which(name)))
    candidates.append(Path.home() / "Downloads" / "RF_Measure" / "bin" / "hackrf_sweep.exe")
    candidates.append(Path("C:/Users/dongj/Downloads/RF_Measure/bin/hackrf_sweep.exe"))
    return next((p for p in candidates if p.is_file()), None)


def find_demo_zip() -> Path | None:
    for root in (BUNDLE_DIR, APP_DIR, THIS_DIR):
        v2 = root / "measured_v2"
        if v2.is_dir():
            match = next(v2.glob("*corner-active-01*.zip"), None) or next(v2.glob("*.zip"), None)
            if match is not None:
                return match
    return None


def _http_json(
    base_url: str,
    method: str,
    path: str,
    body: Any = None,
    *,
    token: str = "",
    timeout: float = 5.0,
) -> tuple[int, dict[str, str], Any]:
    url = f"{base_url.rstrip('/')}{path}"
    headers = {"Accept": "application/json"}
    if token:
        headers["Authorization"] = f"Bearer {token}"
    data = None
    if body is not None:
        data = json.dumps(body, ensure_ascii=False, allow_nan=False).encode("utf-8")
        headers["Content-Type"] = "application/json"
    req = urllib.request.Request(url, data=data, headers=headers, method=method)
    try:
        with urllib.request.urlopen(req, timeout=timeout) as resp:
            raw = resp.read().decode("utf-8", errors="replace")
            hdrs = {k.lower(): v for k, v in resp.headers.items()}
            return resp.status, hdrs, (json.loads(raw) if raw.strip() else {})
    except urllib.error.HTTPError as exc:
        raw = exc.read().decode("utf-8", errors="replace") if exc.fp else ""
        raise RuntimeError(f"{path}: HTTP {exc.code} {raw[:300]}") from exc
    except urllib.error.URLError as exc:
        raise RuntimeError(f"{path}: {exc.reason}") from exc


def probe_server(base_url: str, token: str = "") -> tuple[bool, str, str]:
    """Return (ok, event_source, detail_message) for the configured B backend."""
    if not base_url:
        return False, "", "서버 주소 미설정"
    try:
        status, headers, _ = _http_json(base_url, "GET", SNAPSHOT_PATH, token=token, timeout=4.0)
        if status == 200:
            src = headers.get("x-rf-event-source", "unknown")
            return True, src, f"연결됨 ({src})"
        return False, "", f"HTTP {status}"
    except RuntimeError as exc:
        return False, "", str(exc)


def login_to_server(
    base_url: str,
    username: str,
    password: str,
    *,
    timeout: float = 5.0,
) -> dict[str, str]:
    """Authenticate with ID/PW and return server-issued Bearer token info."""
    clean_url = normalize_url(base_url)
    clean_user = username.strip()
    if not clean_url:
        raise RuntimeError("서버 주소를 입력하세요.")
    if not clean_user or not password:
        raise RuntimeError("아이디와 비밀번호를 입력하세요.")
    _, _, data = _http_json(
        clean_url,
        "POST",
        AUTH_LOGIN_PATH,
        {"username": clean_user, "password": password},
        timeout=timeout,
    )
    if not isinstance(data, dict) or not data.get("token"):
        raise RuntimeError("서버에서 토큰을 받지 못했습니다.")
    return {
        "token": str(data["token"]),
        "username": str(data.get("username", clean_user)),
        "role": str(data.get("role", "ADMIN")),
    }


def verify_token(base_url: str, token: str, *, timeout: float = 4.0) -> dict[str, str] | None:
    """Return {'username': ..., 'role': ...} if token is accepted by B backend, else None."""
    clean_url = normalize_url(base_url)
    if not clean_url or not token:
        return None
    try:
        _, _, data = _http_json(clean_url, "GET", AUTH_ME_PATH, token=token, timeout=timeout)
    except RuntimeError:
        return None
    if not isinstance(data, dict) or not data.get("username"):
        return None
    return {"username": str(data["username"]), "role": str(data.get("role", ""))}


def logout_from_server(base_url: str, token: str, *, timeout: float = 4.0) -> None:
    """Best-effort server-side token revocation."""
    clean_url = normalize_url(base_url)
    if not clean_url or not token:
        return
    with contextlib.suppress(RuntimeError):
        _http_json(clean_url, "POST", AUTH_LOGOUT_PATH, token=token, timeout=timeout)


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
        evidence.append(
            {
                "label": f"ch{cue.top_channel} 95백분위 전력(p95)",
                "current": round(float(np.mean(np.asarray(row["p95_relative_db"])[mask])), 2),
                "baseline": round(float(np.mean(base_p95[mask])), 2),
                "unit": "dB",
            }
        )
    if base_occ is not None and "occupancy_6db" in row:
        evidence.append(
            {
                "label": f"ch{cue.top_channel} +6dB 점유율",
                "current": round(float(np.mean(np.asarray(row["occupancy_6db"])[mask])), 4),
                "baseline": round(float(np.mean(base_occ[mask])), 4),
                "unit": "ratio",
            }
        )
    return evidence


def _window_state(cue: CueResult, side: Side | None, event_source: str) -> str:
    if side == "OUTSIDE":
        return "NORMAL"
    if cue.is_alert or cue.signal_class == "WIDEBAND_FHSS_CANDIDATE":
        return "ALERT"
    # The derive server starts a mobile event for *any* non-NORMAL prediction,
    # including the first threshold crossing before the detector confirms an alert.
    return "OBSERVE" if event_source == "model" and cue.score > cue.threshold else "NORMAL"


class StdlibBackendPublisher:
    """Zero-dependency HTTP publisher from desktop app to B backend (model or derive mode)."""

    def __init__(
        self,
        base_url: str,
        *,
        token: str = "",
        session_id: str,
        display_name: str,
        sensor_id: str = "hackrf-pro-01",
        band_name: str = "2.4GHz",
        mode: str = "LIVE",
    ) -> None:
        self.base_url = base_url.rstrip("/")
        self.token = token
        self.session_id = session_id
        self.display_name = display_name
        self.sensor_id = sensor_id
        self.band_name = band_name
        self.mode = mode
        self.event_source = "model"
        self.active_session: dict[str, Any] | None = None
        self.active_event: dict[str, Any] | None = None
        self.outside_active = False
        self._derived_band: str | None = None
        self.totals: Counter[str] = Counter()

    def ensure_started(self, started_at: str) -> None:
        if self.active_session is not None:
            return
        _, headers, snap = _http_json(self.base_url, "GET", SNAPSHOT_PATH, token=self.token)
        self.event_source = headers.get("x-rf-event-source", "model")
        current = snap.get("session") if isinstance(snap, dict) else None
        if current and current.get("status") == "RUNNING":
            self.session_id = str(current["session_id"])
            self.active_session = current
            return
        session = {
            "session_id": self.session_id,
            "display_name": self.display_name,
            "mode": self.mode,
            "status": "RUNNING",
            "started_at": started_at,
        }
        _http_json(
            self.base_url,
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
            token=self.token,
        )
        self.active_session = session

    def publish_window(
        self,
        row: dict[str, Any],
        cue: CueResult,
        *,
        side: Side | None = None,
        base_p95: np.ndarray | None = None,
        base_occ: np.ndarray | None = None,
    ) -> str:
        now = _utc_iso(str(row["timestamp"]))
        self.ensure_started(now)
        disp_score = _display_score(cue.score, cue.threshold)
        rf_state = _window_state(cue, side, self.event_source)
        pred_band = (
            "BLE"
            if self.event_source == "derive"
            and rf_state == "ALERT"
            and cue.signal_class == "WIDEBAND_FHSS_CANDIDATE"
            else self.band_name
        )
        prediction = {
            "sensor_id": self.sensor_id,
            "band_name": pred_band,
            "timestamp": now,
            "anomaly_score": disp_score,
            "state": rf_state,
            "model_version": MODEL_VERSION,
            "strongest_features": [f"room_{side.lower()}"] if side else [],
        }
        batch = [prediction]
        if self._derived_band and self._derived_band != pred_band:
            # Derive tracks each band separately. Close the old band without inventing a score.
            batch.insert(
                0,
                dict(
                    prediction,
                    band_name=self._derived_band,
                    state="NORMAL",
                    anomaly_score=None,
                    strongest_features=[],
                ),
            )
        _, _, counts = _http_json(
            self.base_url,
            "POST",
            PREDICTIONS_PATH,
            batch,
            token=self.token,
        )
        self.totals["predictions"] += len(batch)
        if isinstance(counts, dict):
            self.totals.update(counts)

        if self.event_source != "model":
            self._derived_band = pred_band if rf_state == "ALERT" else None
            return rf_state

        if rf_state == "ALERT":
            started_at = self.active_event["started_at"] if self.active_event else now
            duration_s = max(
                0.0,
                (datetime.fromisoformat(now) - datetime.fromisoformat(started_at)).total_seconds(),
            )
            is_fhss = cue.signal_class == "WIDEBAND_FHSS_CANDIDATE"
            location_hint = (
                f"{self.band_name} 광대역 FHSS"
                if is_fhss
                else f"{self.band_name} ch{cue.top_channel} ({cue.top_channel_prob * 100:.0f}%)"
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
                "location_hint": location_hint,
                "reason_codes": (
                    ["PERSISTENT_SIGNAL", "WIDEBAND_FHSS"]
                    if is_fhss
                    else ["PERSISTENT_SIGNAL", "OCCUPANCY_INCREASE"]
                ),
                "explanation": (
                    f"{self.band_name} 광대역 호핑(FHSS) 지속 감지 — ESP32 블루투스(BLE) 대역 전환"
                    if is_fhss
                    else f"{self.band_name} ch{cue.top_channel} ({cue.top_channel_prob * 100:.0f}%) "
                    "지속 이상 감지 — ESP32 2.4GHz 핫스팟 근방 확인 권장"
                ),
                "evidence": _build_evidence(row, cue, base_p95, base_occ),
            }
            if side == "INSIDE":
                event_payload["explanation"] = (
                    "시험장 내부 추정 (INSIDE) · " + event_payload["explanation"]
                )
                event_payload["reason_codes"].append("ROOM_INSIDE")
            _http_json(
                self.base_url,
                "POST",
                MESSAGES_PATH,
                {
                    "schema_version": "1.0",
                    "type": "event_upsert",
                    "emitted_at": now,
                    "message_id": _stable_id(
                        MODEL_VERSION, self.session_id, "event_upsert", event_payload["event_id"], now
                    ),
                    "payload": event_payload,
                },
                token=self.token,
            )
            self.totals["event_upsert"] += 1
            self.active_event = event_payload
        elif self.active_event is not None:
            reason = (
                "시험장 외부 신호로 추정되어 추적을 종료했습니다."
                if side == "OUTSIDE"
                else "이상 신호가 기준선 아래로 내려가 추적을 종료했습니다."
            )
            self._close_event(now, reason)
        return rf_state

    def _close_event(self, end_ts: str, reason: str, tag: str = "event_closed") -> None:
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
        _http_json(
            self.base_url,
            "POST",
            MESSAGES_PATH,
            {
                "schema_version": "1.0",
                "type": "event_closed",
                "emitted_at": end_ts,
                "message_id": _stable_id(
                    MODEL_VERSION, self.session_id, tag, closed["event_id"], end_ts
                ),
                "payload": closed,
            },
            token=self.token,
        )
        self.totals["event_closed"] += 1
        self.active_event = None

    def finish(self) -> None:
        if self.active_event is not None:
            self._close_event(self.active_event["updated_at"], "세션이 종료됐습니다.", "event_closed_finish")
        if self.active_session is not None:
            finished = dict(self.active_session, status="FINISHED")
            _http_json(self.base_url, "PUT", SESSION_PATH, {"session": finished}, token=self.token)
            self.active_session = finished


def process_window(
    row: dict[str, Any],
    det: SpectralCueDetector,
    boundary: RoomBoundary | None,
    worker: ThreadPoolExecutor,
    pub: StdlibBackendPublisher,
    *,
    block_outside: bool = True,
) -> dict[str, Any]:
    """One live or replay window, one anomaly update, one server request for scores."""
    if boundary is None:
        cue, side = det.score_window(row), None
    else:
        cue, side = boundary.score_with(det, row, worker)
        # The detector holds ALERT for one quiet window. A fading outside signal can
        # look like weak Wi-Fi or FHSS in that window. Don't open a new event for it.
        if pub.outside_active and cue.is_alert and cue.score <= cue.threshold:
            side = "OUTSIDE"
        elif cue.signal_class != "NARROWBAND_WIFI_CANDIDATE":
            side = None
    pub.outside_active = bool(block_outside and side == "OUTSIDE")
    effective_side: Side | None = side if (block_outside or side != "OUTSIDE") else None

    try:
        state = pub.publish_window(
            row, cue, side=effective_side, base_p95=det._base_p95, base_occ=det._base_occ
        )
        status = "서버 전송 성공"
    except RuntimeError as exc:
        state = _window_state(cue, effective_side, pub.event_source)
        status = f"서버 전송 실패: {exc}"
    return {
        "type": "window",
        "row": row,
        "cue": cue,
        "side": side,
        "rf_state": state,
        "send_status": status,
    }


# --- Tkinter Native Dashboard UI ---------------------------------------------

BG = "#0b1120"
PANEL = "#111827"
CARD = "#1e293b"
BORDER = "#334155"
FG = "#f8fafc"
MUTED = "#94a3b8"
CYAN = "#38bdf8"
AMBER = "#f59e0b"
RED = "#ef4444"
GREEN = "#22c55e"


def run_gui(initial_cfg: RuntimeConfig) -> int:
    import tkinter as tk
    from tkinter import messagebox

    root = tk.Tk()
    root.title("RFHackertone — HackRF Pro 실시간 감시 & 감독관 단말(ESP32) 연동 대시보드")
    root.geometry("1220x780")
    root.minsize(980, 660)
    root.configure(bg=BG)

    cfg = initial_cfg
    ui_queue: queue.Queue[dict[str, Any]] = queue.Queue()
    stop_event = threading.Event()
    worker_ref: dict[str, threading.Thread | None] = {"thread": None}
    stream_ref: dict[str, SweepStream | None] = {"stream": None}
    block_outside_var = tk.BooleanVar(value=cfg.block_outside)

    state_data: dict[str, Any] = {
        "base_p95": None,
        "cur_p95": None,
        "cur_mean": None,
        "scores": [],
        "threshold": 2.5,
        "probs": dict.fromkeys(range(1, 14), 1.0 / 13.0),
        "top_ch": 6,
    }

    # --- Top Bar ---
    top = tk.Frame(root, bg=PANEL, height=56, padx=14, pady=8)
    top.pack(fill="x")
    tk.Label(top, text="RFHackertone HackRF Pro Monitor", bg=PANEL, fg=FG, font=("Segoe UI", 14, "bold")).pack(side="left")

    server_badge = tk.Label(top, text="서버 확인 중...", bg=CARD, fg=MUTED, font=("Segoe UI", 10, "bold"), padx=10, pady=4)
    server_badge.pack(side="left", padx=(14, 6))

    auth_badge = tk.Label(
        top,
        text=f"계정: {cfg.username}" if cfg.username and cfg.ingest_token else "미로그인",
        bg=CARD,
        fg=GREEN if (cfg.username and cfg.ingest_token) else AMBER,
        font=("Segoe UI", 10, "bold"),
        padx=10,
        pady=4,
    )
    auth_badge.pack(side="left", padx=4)

    btn_frame = tk.Frame(top, bg=PANEL)
    btn_frame.pack(side="right")

    def make_btn(text: str, bg: str, cmd: Any) -> tk.Button:
        return tk.Button(
            btn_frame,
            text=text,
            bg=bg,
            fg=FG,
            activebackground=bg,
            activeforeground=FG,
            relief="flat",
            font=("Segoe UI", 10, "bold"),
            padx=12,
            pady=5,
            cursor="hand2",
            command=cmd,
        )

    # --- Status Banner ---
    banner = tk.Frame(root, bg=CARD, padx=16, pady=10)
    banner.pack(fill="x", padx=12, pady=(10, 6))
    banner_title = tk.Label(banner, text="대기 중 — HackRF Pro 연결 후 [실시간 탐지 시작]을 누르세요", bg=CARD, fg=FG, font=("Segoe UI", 13, "bold"))
    banner_title.pack(anchor="w")
    banner_sub = tk.Label(banner, text=f"메인 서버: {cfg.server_url} | 구역: {cfg.zone}", bg=CARD, fg=MUTED, font=("Segoe UI", 10))
    banner_sub.pack(anchor="w")

    # --- Main Grid ---
    body = tk.Frame(root, bg=BG)
    body.pack(fill="both", expand=True, padx=12, pady=(4, 12))
    body.columnconfigure(0, weight=3)
    body.columnconfigure(1, weight=2)
    body.rowconfigure(0, weight=1)
    body.rowconfigure(1, weight=1)

    spec_card = tk.Frame(body, bg=PANEL, highlightbackground=BORDER, highlightthickness=1)
    spec_card.grid(row=0, column=0, sticky="nsew", padx=(0, 6), pady=(0, 6))
    tk.Label(spec_card, text="실시간 2.4 GHz 스펙트럼 (2400~2484 MHz · 84빈 · p95 vs 기준선)", bg=PANEL, fg=FG, font=("Segoe UI", 10, "bold"), padx=10, pady=6).pack(anchor="w")
    spec_canvas = tk.Canvas(spec_card, bg=BG, highlightthickness=0)
    spec_canvas.pack(fill="both", expand=True, padx=8, pady=(0, 8))

    score_card = tk.Frame(body, bg=PANEL, highlightbackground=BORDER, highlightthickness=1)
    score_card.grid(row=1, column=0, sticky="nsew", padx=(0, 6), pady=(6, 0))
    tk.Label(score_card, text="ML 이상 점수 시계열 (p95 + occupancy_6db · 주황 점선 = 보정 임계값)", bg=PANEL, fg=FG, font=("Segoe UI", 10, "bold"), padx=10, pady=6).pack(anchor="w")
    score_canvas = tk.Canvas(score_card, bg=BG, highlightthickness=0)
    score_canvas.pack(fill="both", expand=True, padx=8, pady=(0, 8))

    right_top = tk.Frame(body, bg=PANEL, highlightbackground=BORDER, highlightthickness=1)
    right_top.grid(row=0, column=1, sticky="nsew", padx=(6, 0), pady=(0, 6))
    tk.Label(right_top, text="Wi-Fi 채널별 이상 확률 & 감독관 폰(ESP32) 연동", bg=PANEL, fg=FG, font=("Segoe UI", 10, "bold"), padx=10, pady=6).pack(anchor="w")
    cue_lbl = tk.Label(right_top, text="ESP32 전송 상태: 대기 중", bg=CARD, fg=CYAN, font=("Segoe UI", 10, "bold"), padx=10, pady=6, anchor="w")
    cue_lbl.pack(fill="x", padx=8, pady=(0, 6))
    ch_canvas = tk.Canvas(right_top, bg=BG, highlightthickness=0)
    ch_canvas.pack(fill="both", expand=True, padx=8, pady=(0, 8))

    right_bot = tk.Frame(body, bg=PANEL, highlightbackground=BORDER, highlightthickness=1)
    right_bot.grid(row=1, column=1, sticky="nsew", padx=(6, 0), pady=(6, 0))
    tk.Label(right_bot, text="실시간 탐지 · 메인 서버 전송 로그", bg=PANEL, fg=FG, font=("Segoe UI", 10, "bold"), padx=10, pady=6).pack(anchor="w")
    log_box = tk.Text(right_bot, bg=BG, fg="#cbd5e1", font=("Consolas", 9), relief="flat", wrap="word", state="disabled")
    log_box.pack(fill="both", expand=True, padx=8, pady=(0, 8))

    def append_log(text: str) -> None:
        stamp = datetime.now().strftime("%H:%M:%S")
        log_box.configure(state="normal")
        log_box.insert("end", f"[{stamp}] {text}\n")
        log_box.see("end")
        log_box.configure(state="disabled")

    def draw_charts() -> None:
        # 1. Spectrum chart
        spec_canvas.delete("all")
        w, h = max(200, spec_canvas.winfo_width()), max(120, spec_canvas.winfo_height())
        ml, mr, mt, mb = 44, 14, 14, 24
        pw, ph = max(10, w - ml - mr), max(10, h - mt - mb)
        ymin, ymax = -80.0, -10.0

        def sx(i: int) -> float:
            return ml + pw * i / 83.0

        def sy(db: float) -> float:
            return mt + ph * (1.0 - max(0.0, min(1.0, (db - ymin) / (ymax - ymin))))

        for db in (-70, -55, -40, -25):
            y = sy(db)
            spec_canvas.create_line(ml, y, w - mr, y, fill="#1e293b")
            spec_canvas.create_text(ml - 6, y, text=f"{db}", fill=MUTED, anchor="e", font=("Segoe UI", 8))
        for ch, mhz in ((1, 2412), (6, 2437), (11, 2462)):
            x = sx(mhz - 2400)
            spec_canvas.create_line(x, mt, x, mt + ph, fill="#1e293b", dash=(3, 3))
            spec_canvas.create_text(x, mt + ph + 12, text=f"ch{ch}", fill=MUTED, font=("Segoe UI", 8))

        base = state_data["base_p95"]
        cur = state_data["cur_p95"]
        if base is not None and len(base) == 84:
            pts = [v for i, db in enumerate(base) for v in (sx(i), sy(float(db)))]
            spec_canvas.create_line(*pts, fill="#64748b", width=1.5)
        if cur is not None and len(cur) == 84:
            pts = [v for i, db in enumerate(cur) for v in (sx(i), sy(float(db)))]
            spec_canvas.create_line(*pts, fill=CYAN, width=2.2)

        # 2. Score timeline chart
        score_canvas.delete("all")
        sw, sh = max(200, score_canvas.winfo_width()), max(120, score_canvas.winfo_height())
        spw, sph = max(10, sw - ml - mr), max(10, sh - mt - mb)
        scores: list[tuple[float, bool]] = state_data["scores"][-40:]
        thr = float(state_data["threshold"])
        smax = max([thr * 1.4, 5.0, *(s for s, _ in scores)]) * 1.1

        def ty(v: float) -> float:
            return mt + sph * (1.0 - max(0.0, min(1.0, v / smax)))

        y_thr = ty(thr)
        score_canvas.create_line(ml, y_thr, sw - mr, y_thr, fill=AMBER, width=1.5, dash=(5, 4))
        score_canvas.create_text(sw - mr - 4, y_thr - 8, text=f"임계값 {thr:.2f}", fill=AMBER, anchor="e", font=("Segoe UI", 8))
        if scores:
            step = spw / max(1, len(scores) - 1)
            pts = []
            for i, (val, is_alert) in enumerate(scores):
                x = ml + i * step
                y = ty(val)
                pts.extend((x, y))
                color = RED if is_alert else CYAN
                score_canvas.create_oval(x - 3.5, y - 3.5, x + 3.5, y + 3.5, fill=color, outline="")
            if len(pts) >= 4:
                score_canvas.create_line(*pts, fill=CYAN, width=2)

        # 3. Channel probability bars
        ch_canvas.delete("all")
        cw, ch_h = max(180, ch_canvas.winfo_width()), max(140, ch_canvas.winfo_height())
        probs: dict[int, float] = state_data["probs"]
        row_h = max(12.0, (ch_h - 12) / 13.0)
        for ch in range(1, 14):
            y0 = 6 + (ch - 1) * row_h
            p = float(probs.get(ch, 0.0))
            bar_w = max(2.0, (cw - 92) * min(1.0, p))
            fill = RED if ch == state_data["top_ch"] and p >= 0.22 else CYAN
            ch_canvas.create_text(32, y0 + row_h / 2, text=f"ch{ch:02d}", fill=FG, anchor="e", font=("Consolas", 8))
            ch_canvas.create_rectangle(38, y0 + 2, 38 + bar_w, y0 + row_h - 3, fill=fill, outline="")
            ch_canvas.create_text(cw - 6, y0 + row_h / 2, text=f"{p * 100:4.1f}%", fill=MUTED, anchor="e", font=("Consolas", 8))

    def refresh_server_status() -> None:
        def _probe() -> None:
            ok, src, detail = probe_server(cfg.server_url, cfg.ingest_token)
            ui_queue.put({"type": "server_status", "ok": ok, "src": src, "detail": detail})

        threading.Thread(target=_probe, daemon=True).start()

    def stop_worker() -> None:
        stop_event.set()
        active = stream_ref["stream"]
        if active is not None:
            active.close()
        append_log("탐지 중지 요청됨 (HackRF 스트림 즉시 종료).")

    def _run_session(mode: str) -> None:
        stop_event.clear()
        det = SpectralCueDetector(use_v2_features=True)
        sid = f"hackrf-pe-{datetime.now(UTC).strftime('%Y%m%dT%H%M%SZ')}-{secrets.token_hex(3)}"
        pub = StdlibBackendPublisher(
            cfg.server_url,
            token=cfg.ingest_token,
            session_id=sid,
            display_name=f"HackRF Pro ({cfg.zone})",
            sensor_id=cfg.sensor_id,
            mode="REPLAY" if mode == "replay" else "LIVE",
        )
        worker = ThreadPoolExecutor(max_workers=1, thread_name_prefix="room-side")
        boundary = None
        try:
            if mode == "replay":
                demo_zip = find_demo_zip()
                if demo_zip is None:
                    ui_queue.put({"type": "error", "text": "시연용 measured_v2 ZIP 파일을 찾을 수 없습니다."})
                    return
                sess = load_zip_file(demo_zip)
                off_rows = [r for r in sess.rows if r["phase"] == "HOTSPOT_OFF"]
                det.fit_baseline(off_rows[:8])
                boundary = RoomBoundary(off_rows[:8], CHANNEL_MASKS)
                ui_queue.put({
                    "type": "baseline_ready",
                    "threshold": det.threshold,
                    "base_p95": det._base_p95.tolist() if det._base_p95 is not None else None,
                    "text": f"시연 리플레이 시작 ({demo_zip.name}, 임계값={det.threshold:.2f})",
                })
                for row in sess.rows[8:]:
                    if stop_event.is_set():
                        break
                    row_copy = dict(row, timestamp=_utc_iso())
                    ui_queue.put(
                        process_window(row_copy, det, boundary, worker, pub, block_outside=block_outside_var.get())
                    )
                    time.sleep(1.0)
            else:
                sweep_path = find_hackrf_sweep()
                if sweep_path is None:
                    ui_queue.put({
                        "type": "error",
                        "text": "hackrf_sweep.exe를 찾지 못했습니다. RF_Measure\\bin 폴더 또는 HackRF 연결을 확인하세요.",
                    })
                    return
                measure_hackrf.SWEEP = sweep_path
                preset = BAND_BY_NAME["2.4g"]
                baseline_rows: list[dict[str, Any]] = []
                wid = 0
                ui_queue.put({"type": "log", "text": f"HackRF Pro 실시간 수신 시작 ({sweep_path.name})"})
                with SweepStream(preset, cfg.lna_db, cfg.vga_db, cfg.amp) as stream:
                    stream_ref["stream"] = stream
                    start = time.monotonic()
                    while not stop_event.is_set():
                        end = start + (wid + 1) * cfg.window_s
                        band = stream.collect_until(end)
                        if stop_event.is_set() or not band:
                            break
                        row = {
                            "timestamp": _utc_iso(),
                            "session_id": sid,
                            "zone_id": cfg.zone,
                            "phase": "LIVE",
                            "window_id": wid,
                            "window_seconds": cfg.window_s,
                            **band,
                        }
                        wid += 1
                        if not det._fitted:
                            baseline_rows.append(row)
                            ui_queue.put({
                                "type": "calibrating",
                                "done": len(baseline_rows),
                                "total": cfg.baseline_windows,
                                "cur_p95": row.get("p95_relative_db"),
                            })
                            if len(baseline_rows) >= cfg.baseline_windows:
                                det.fit_baseline(baseline_rows)
                                if cfg.window_s == 10:
                                    boundary = RoomBoundary(baseline_rows, CHANNEL_MASKS)
                                else:
                                    ui_queue.put({
                                        "type": "log",
                                        "text": "안팎 분류는 10초 창에서만 지원됩니다. 기존 이상 탐지를 유지합니다.",
                                    })
                                ui_queue.put({
                                    "type": "baseline_ready",
                                    "threshold": det.threshold,
                                    "base_p95": det._base_p95.tolist() if det._base_p95 is not None else None,
                                    "text": f"정상 기준선 확정 (임계값={det.threshold:.2f}) — 실시간 이상 탐지 시작!",
                                })
                            continue
                        ui_queue.put(
                            process_window(row, det, boundary, worker, pub, block_outside=block_outside_var.get())
                        )
        except Exception as exc:
            ui_queue.put({"type": "error", "text": str(exc)})
        finally:
            stream_ref["stream"] = None
            worker.shutdown()
            with contextlib.suppress(Exception):
                pub.finish()
            ui_queue.put({"type": "stopped"})

    def start_mode(mode: str) -> None:
        if worker_ref["thread"] is not None and worker_ref["thread"].is_alive():
            messagebox.showinfo("실행 중", "이미 탐지가 실행 중입니다. 먼저 [중지]를 누르세요.")
            return
        state_data["scores"].clear()
        t = threading.Thread(target=_run_session, args=(mode,), daemon=True)
        worker_ref["thread"] = t
        t.start()

    login_dialog_ref: dict[str, Any] = {"win": None}

    def open_login_dialog(initial_hint: str = "") -> None:
        existing = login_dialog_ref["win"]
        if existing is not None and existing.winfo_exists():
            existing.lift()
            return
        dlg = tk.Toplevel(root)
        login_dialog_ref["win"] = dlg
        dlg.title("서버 로그인 — RFHackertone")
        dlg.geometry("430x310")
        dlg.resizable(False, False)
        dlg.configure(bg=PANEL)
        dlg.transient(root)
        dlg.grab_set()

        tk.Label(dlg, text="메인 서버 계정 로그인", bg=PANEL, fg=FG, font=("Segoe UI", 13, "bold")).pack(
            anchor="w", padx=18, pady=(16, 4)
        )
        tk.Label(
            dlg,
            text=initial_hint or "서버에서 발급된 아이디·비밀번호로 인증 토큰을 발급받습니다.",
            bg=PANEL,
            fg=MUTED,
            font=("Segoe UI", 9),
        ).pack(anchor="w", padx=18, pady=(0, 10))

        form = tk.Frame(dlg, bg=PANEL)
        form.pack(fill="x", padx=18)

        def add_field(label: str, default: str, show: str = "") -> tk.Entry:
            tk.Label(form, text=label, bg=PANEL, fg=FG, font=("Segoe UI", 9, "bold")).pack(anchor="w", pady=(6, 2))
            entry = tk.Entry(
                form,
                bg=BG,
                fg=FG,
                insertbackground=FG,
                relief="flat",
                font=("Segoe UI", 10),
                show=show,
            )
            entry.insert(0, default)
            entry.pack(fill="x", ipady=5)
            return entry

        url_entry = add_field("메인 서버 주소", cfg.server_url)
        user_entry = add_field("아이디", cfg.username or "admin")
        pw_entry = add_field("비밀번호", "", show="*")

        status_lbl = tk.Label(dlg, text="", bg=PANEL, fg=AMBER, font=("Segoe UI", 9), wraplength=390, justify="left")
        status_lbl.pack(anchor="w", padx=18, pady=(8, 4))

        actions = tk.Frame(dlg, bg=PANEL)
        actions.pack(fill="x", padx=18, pady=(6, 14))

        def do_login(_event: Any = None) -> None:
            url_val = normalize_url(url_entry.get())
            user_val = user_entry.get().strip()
            pw_val = pw_entry.get()
            if not url_val or not user_val or not pw_val:
                status_lbl.configure(text="서버 주소, 아이디, 비밀번호를 모두 입력하세요.", fg=RED)
                return
            status_lbl.configure(text="서버 인증 중...", fg=CYAN)
            login_btn.configure(state="disabled")

            def _worker() -> None:
                try:
                    info = login_to_server(url_val, user_val, pw_val)
                except RuntimeError as exc:
                    ui_queue.put({"type": "login_fail", "dlg": dlg, "lbl": status_lbl, "btn": login_btn, "text": str(exc)})
                    return
                ui_queue.put({"type": "login_ok", "dlg": dlg, "url": url_val, "info": info})

            threading.Thread(target=_worker, daemon=True).start()

        def do_logout() -> None:
            old_tok = cfg.ingest_token
            old_url = cfg.server_url
            cfg.ingest_token = ""
            cfg.username = ""
            save_runtime_config(cfg)
            auth_badge.configure(text="미로그인", fg=AMBER)
            append_log("로그아웃 완료 (저장된 토큰 삭제됨)")
            if old_tok:
                threading.Thread(target=logout_from_server, args=(old_url, old_tok), daemon=True).start()
            status_lbl.configure(text="로그아웃되었습니다. 다시 로그인하세요.", fg=MUTED)

        login_btn = tk.Button(
            actions,
            text="로그인",
            bg="#0284c7",
            fg=FG,
            relief="flat",
            font=("Segoe UI", 10, "bold"),
            padx=16,
            pady=5,
            cursor="hand2",
            command=do_login,
        )
        login_btn.pack(side="left")

        if cfg.ingest_token:
            tk.Button(
                actions,
                text="로그아웃",
                bg="#475569",
                fg=FG,
                relief="flat",
                font=("Segoe UI", 10),
                padx=12,
                pady=5,
                cursor="hand2",
                command=do_logout,
            ).pack(side="left", padx=(8, 0))

        tk.Button(
            actions,
            text="닫기",
            bg=CARD,
            fg=MUTED,
            relief="flat",
            font=("Segoe UI", 10),
            padx=12,
            pady=5,
            cursor="hand2",
            command=dlg.destroy,
        ).pack(side="right")

        dlg.bind("<Return>", do_login)
        (pw_entry if user_entry.get().strip() else user_entry).focus_set()

    def on_toggle_block_outside() -> None:
        cfg.block_outside = bool(block_outside_var.get())
        save_runtime_config(cfg)
        append_log(f"3-NN 실외 신호 차단: {'켜짐(ON)' if cfg.block_outside else '꺼짐(OFF · 참고 표시만)'}")

    tk.Checkbutton(
        btn_frame,
        text="실외 차단(3-NN)",
        variable=block_outside_var,
        command=on_toggle_block_outside,
        bg=PANEL,
        fg=MUTED,
        selectcolor=BG,
        activebackground=PANEL,
        activeforeground=FG,
        font=("Segoe UI", 9, "bold"),
        cursor="hand2",
    ).pack(side="left", padx=(0, 8))
    make_btn("실시간 탐지 시작", "#0284c7", lambda: start_mode("live")).pack(side="left", padx=4)
    make_btn("시연 리플레이", "#4f46e5", lambda: start_mode("replay")).pack(side="left", padx=4)
    make_btn("중지", "#475569", stop_worker).pack(side="left", padx=4)
    make_btn("로그인 / 서버", "#334155", open_login_dialog).pack(side="left", padx=4)

    def poll_queue() -> None:
        dirty = False
        while True:
            try:
                ev = ui_queue.get_nowait()
            except queue.Empty:
                break
            kind = ev["type"]
            if kind == "server_status":
                color = GREEN if ev["ok"] else AMBER
                server_badge.configure(text=f"서버: {ev['detail']}", fg=color)
                append_log(f"서버 점검 ({cfg.server_url}): {ev['detail']}")
            elif kind == "auth_ok":
                cfg.username = ev["username"]
                auth_badge.configure(text=f"계정: {cfg.username}", fg=GREEN)
                append_log(f"저장된 토큰 자동 로그인 확인: {cfg.username}")
            elif kind == "auth_required":
                auth_badge.configure(text="미로그인", fg=AMBER)
                open_login_dialog(ev.get("reason", ""))
            elif kind == "login_ok":
                info = ev["info"]
                cfg.server_url = ev["url"]
                cfg.ingest_token = info["token"]
                cfg.username = info["username"]
                save_runtime_config(cfg)
                auth_badge.configure(text=f"계정: {cfg.username}", fg=GREEN)
                banner_sub.configure(text=f"메인 서버: {cfg.server_url} | 구역: {cfg.zone}")
                append_log(f"로그인 성공: {cfg.username} ({cfg.server_url})")
                dlg = ev["dlg"]
                if dlg.winfo_exists():
                    dlg.destroy()
                refresh_server_status()
            elif kind == "login_fail":
                dlg = ev["dlg"]
                if dlg.winfo_exists():
                    ev["lbl"].configure(text=f"로그인 실패: {ev['text']}", fg=RED)
                    ev["btn"].configure(state="normal")
            elif kind == "log":
                append_log(ev["text"])
            elif kind == "calibrating":
                done, total = ev["done"], ev["total"]
                banner.configure(bg="#451a03")
                banner_title.configure(bg="#451a03", fg=AMBER, text=f"정상 기준선 학습 중 ({done}/{total}창)...")
                banner_sub.configure(bg="#451a03", text=f"메인 서버: {cfg.server_url} | 신호 OFF 상태 유지")
                state_data["cur_p95"] = ev["cur_p95"]
                append_log(f"기준선 수집 {done}/{total}")
                dirty = True
            elif kind == "baseline_ready":
                state_data["threshold"] = ev["threshold"]
                state_data["base_p95"] = ev["base_p95"]
                banner.configure(bg="#052e16")
                banner_title.configure(bg="#052e16", fg=GREEN, text="정상 감시 중 — 이상 RF 신호 없음")
                banner_sub.configure(bg="#052e16", text=f"메인 서버: {cfg.server_url} | 보정 임계값: {ev['threshold']:.2f}")
                append_log(ev["text"])
                dirty = True
            elif kind == "window":
                row = ev["row"]
                cue: CueResult = ev["cue"]
                rf_state: str = ev["rf_state"]
                side: Side | None = ev["side"]
                state_data["cur_p95"] = row.get("p95_relative_db")
                state_data["scores"].append((cue.score, rf_state == "ALERT"))
                state_data["probs"] = cue.channel_probs
                state_data["top_ch"] = cue.top_channel
                if rf_state != "ALERT" and side == "OUTSIDE":
                    banner.configure(bg="#172554")
                    banner_title.configure(
                        bg="#172554", fg=CYAN,
                        text=f"시험장 외부 추정 (OUTSIDE) · 2.4GHz ch{cue.top_channel} · 모바일 경고 제외",
                    )
                    banner_sub.configure(bg="#172554", text=f"점수 {cue.score:.2f} / 임계값 {cue.threshold:.2f} | {ev['send_status']}")
                    cue_lbl.configure(fg=CYAN, text="외부 신호 · ESP32 탐색 요청 없음")
                elif rf_state == "ALERT":
                    is_fhss = cue.signal_class == "WIDEBAND_FHSS_CANDIDATE"
                    banner.configure(bg="#450a0a")
                    if is_fhss:
                        banner_title.configure(bg="#450a0a", fg="#fca5a5", text="이상 신호 감지! 2.4GHz 광대역 FHSS (블루투스 패턴)")
                        cue_lbl.configure(fg=AMBER, text=f"BLE 탐색 제안 (B1) | {ev['send_status']}")
                    else:
                        label = (
                            "시험장 내부 추정 (INSIDE)"
                            if side == "INSIDE"
                            else ("이상 신호 감지 (3-NN: 실외 추정)" if side == "OUTSIDE" else "이상 신호 감지")
                        )
                        banner_title.configure(
                            bg="#450a0a",
                            fg="#fca5a5",
                            text=f"{label} · 2.4GHz ch{cue.top_channel} (확률 {cue.top_channel_prob * 100:.0f}%)",
                        )
                        cue_lbl.configure(fg=RED, text=f"Wi-Fi 탐색 제안 (B0 · ch{cue.top_channel}) | {ev['send_status']}")
                    banner_sub.configure(bg="#450a0a", text=f"점수 {cue.score:.2f} / 임계값 {cue.threshold:.2f} | {ev['send_status']}")
                else:
                    banner.configure(bg="#052e16")
                    banner_title.configure(bg="#052e16", fg=GREEN, text="정상 감시 중 — 이상 RF 신호 없음")
                    banner_sub.configure(bg="#052e16", text=f"점수 {cue.score:.2f} / 임계값 {cue.threshold:.2f} | {ev['send_status']}")
                    cue_lbl.configure(fg=CYAN, text=f"ESP32 대기 (최근 최유력 ch{cue.top_channel}) | {ev['send_status']}")
                append_log(
                    f"[{side or rf_state}] score={cue.score:.2f}/{cue.threshold:.2f} ch{cue.top_channel}({cue.top_channel_prob * 100:.0f}%) | {ev['send_status']}"
                )
                dirty = True
            elif kind == "error":
                banner.configure(bg="#450a0a")
                banner_title.configure(bg="#450a0a", fg="#fca5a5", text=f"오류: {ev['text']}")
                append_log(f"오류: {ev['text']}")
            elif kind == "stopped":
                append_log("세션이 종료되었습니다.")
        if dirty:
            draw_charts()
        root.after(150, poll_queue)

    def startup_auth_check() -> None:
        if not cfg.ingest_token:
            ui_queue.put({"type": "auth_required", "reason": "서버 계정으로 로그인하세요 (초기 계정: admin / 1234)"})
            return
        info = verify_token(cfg.server_url, cfg.ingest_token)
        if info is not None:
            ui_queue.put({"type": "auth_ok", "username": info["username"], "role": info["role"]})
        else:
            ui_queue.put({"type": "auth_required", "reason": "저장된 토큰이 유효하지 않습니다. 다시 로그인하세요."})

    def on_close() -> None:
        stop_event.set()
        active = stream_ref["stream"]
        if active is not None:
            active.close()
        kill_stale_hackrf_sweep()
        root.destroy()

    root.bind("<Configure>", lambda _e: draw_charts())
    root.protocol("WM_DELETE_WINDOW", on_close)
    refresh_server_status()
    threading.Thread(target=startup_auth_check, daemon=True).start()
    root.after(200, draw_charts)
    root.after(150, poll_queue)
    if cfg.autostart:
        root.after(800, lambda: start_mode("live"))
    root.mainloop()
    return 0


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description="Native desktop HackRF Pro monitor dashboard")
    parser.add_argument("--url", help="Override main server URL")
    parser.add_argument("--token", help="Override Bearer token")
    parser.add_argument("--username", help="Optional login username")
    parser.add_argument("--password", help="Optional login password (auto-issues token)")
    parser.add_argument("--autostart", action="store_true", help="Start live HackRF detection immediately")
    args = parser.parse_args(argv)

    cfg = load_runtime_config()
    if args.url:
        cfg.server_url = normalize_url(args.url)
    if args.token:
        cfg.ingest_token = args.token
    if args.username:
        cfg.username = args.username
    if args.username and args.password and not args.token:
        info = login_to_server(cfg.server_url, args.username, args.password)
        cfg.ingest_token = info["token"]
        cfg.username = info["username"]
        save_runtime_config(cfg)
    if args.autostart:
        cfg.autostart = True
    return run_gui(cfg)


if __name__ == "__main__":
    raise SystemExit(main())
