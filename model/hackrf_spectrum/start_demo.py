"""One-click HackRF Pro demo launcher with saved settings, dashboard auto-open, and live detection.

Workflow:
  1. Load saved settings from `hackrf_live_config.json` (or `app/mobile/.../server.txt`).
  2. Connect to the team's external main B server (default) OR spin up a local backup B server.
  3. Open the web dashboard automatically in the browser.
  4. Start HackRF Pro live 2.4 GHz detection (`live_to_backend.py`) — or replay a recorded
     v2 session ZIP (`--replay`) — streaming alerts and band/channel cues to the main server,
     which forwards them via SSE to the supervisor's Android phone (with USB ESP32-S3).
"""

from __future__ import annotations

import argparse
import os
import socket
import subprocess
import sys
import time
import webbrowser
from pathlib import Path
from typing import Any

import httpx

THIS_DIR = Path(__file__).resolve().parent
REPO_ROOT = THIS_DIR.parents[1]
if str(THIS_DIR) not in sys.path:
    sys.path.insert(0, str(THIS_DIR))

from hackrf_cue_model import load_zip_file  # noqa: E402
from live_to_backend import (  # noqa: E402
    DEFAULT_CONFIG_PATH,
    default_server_url_from_repo,
    load_saved_config,
    run_live_stream,
    save_config,
)
from replay_to_backend import SNAPSHOT_PATH, replay_session_to_backend  # noqa: E402


def normalize_url(raw: str) -> str:
    cleaned = raw.strip().rstrip("/")
    if not cleaned:
        return ""
    if not cleaned.startswith(("http://", "https://")):
        cleaned = f"http://{cleaned}"
    return cleaned


def detect_lan_ip() -> str:
    try:
        with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as sock:
            sock.connect(("8.8.8.8", 80))
            return str(sock.getsockname()[0])
    except OSError:
        return "127.0.0.1"


def wait_for_server(url: str, timeout_s: float = 10.0) -> tuple[bool, str]:
    deadline = time.monotonic() + timeout_s
    last_err = ""
    while time.monotonic() < deadline:
        try:
            resp = httpx.get(f"{url}{SNAPSHOT_PATH}", timeout=2.0, trust_env=False)
            if resp.status_code == 200:
                source = resp.headers.get("X-RF-Event-Source", "unknown")
                return True, source
            last_err = f"HTTP {resp.status_code}"
        except httpx.HTTPError as exc:
            last_err = str(exc)
        time.sleep(0.4)
    return False, last_err


def _prompt(label: str, default: str | None = None) -> str:
    suffix = f" [기본: {default}]" if default else ""
    value = input(f"{label}{suffix} > ").strip()
    return value or (default or "")


def start_local_backend(port: int, db_path: Path) -> subprocess.Popen[bytes]:
    env = os.environ.copy()
    env["RF_EVENT_SOURCE"] = "model"
    env["RF_DB_PATH"] = str(db_path)
    env["RF_TRAINING_DB_PATH"] = str(db_path.with_name("rf_training_demo.sqlite3"))
    backend_dir = REPO_ROOT / "backend"
    existing_pp = env.get("PYTHONPATH", "")
    env["PYTHONPATH"] = f"{backend_dir}{os.pathsep}{existing_pp}" if existing_pp else str(backend_dir)
    return subprocess.Popen(
        [sys.executable, "-m", "rf_backend", "--host", "0.0.0.0", "--port", str(port)],
        env=env,
    )


def interactive_setup(config_path: Path) -> dict[str, Any]:
    saved = load_saved_config(config_path)
    default_url = saved.get("server_url") or default_server_url_from_repo() or "http://127.0.0.1:8000"
    default_zone = saved.get("zone") or "classroom"
    default_window = str(saved.get("window", 10))
    default_base_win = str(saved.get("baseline_windows", 6))
    default_mode = str(saved.get("launch_mode", "1"))

    print("============================================================")
    print("  RFHackertone HackRF Pro 원클릭 실행기")
    print("  HackRF Pro -> 메인 서버 -> 웹 대시보드 & 감독관 폰(ESP32)")
    print("============================================================")
    if saved:
        print(f"  저장된 설정 불러옴: {config_path.name}")
        print(f"    - 서버 주소: {default_url}")
        print(f"    - 구역/창:   {default_zone} / {default_window}초 (기준선 {default_base_win}창)")
        print("  (Enter만 누르면 저장된 설정 그대로 바로 시작합니다)\n")

    print("실행 모드를 선택하세요:")
    print("  [1] 메인 서버 연결 + 대시보드 열기 + HackRF 실시간 탐지 (기본)")
    print("  [2] 메인 서버 연결 + 대시보드 열기 + 실측 ZIP 리플레이 테스트")
    print("  [3] 이 노트북 로컬 서버 실행 + 대시보드 열기 + HackRF 실시간 탐지")
    mode = _prompt("모드 번호", default_mode)
    if mode not in ("1", "2", "3"):
        mode = "1"

    if mode == "3":
        server_url = "http://127.0.0.1:8000"
        token = saved.get("ingest_token", "")
    else:
        server_url = normalize_url(_prompt("메인 서버 주소 (예: 192.168.0.10:8000)", default_url))
        saved_tok = saved.get("ingest_token") or os.getenv("RF_INGEST_TOKEN") or ""
        tok_hint = "설정됨 (유지하려면 Enter, 지우려면 -)" if saved_tok else "없으면 Enter"
        raw_tok = input(f"서버 인제스트 토큰(RF_INGEST_TOKEN) [{tok_hint}] > ").strip()
        if raw_tok == "-":
            token = ""
        elif raw_tok:
            token = raw_tok
        else:
            token = saved_tok

    default_dash = saved.get("dashboard_url") or server_url
    if mode == "3":
        dashboard_url = server_url
    else:
        dashboard_url = normalize_url(_prompt("대시보드 주소 (메인 서버와 같으면 Enter)", default_dash))

    zone = _prompt("측정 구역 이름", default_zone)
    window = int(_prompt("탐지 윈도우 길이(초)", default_window))
    baseline_windows = int(_prompt("초반 정상 기준선 학습 창 수", default_base_win))

    next_cfg = {
        "launch_mode": mode,
        "server_url": server_url,
        "dashboard_url": dashboard_url,
        "ingest_token": token,
        "zone": zone,
        "sensor_id": saved.get("sensor_id") or "hackrf-pro-01",
        "window": window,
        "baseline_windows": baseline_windows,
        "lna": int(saved.get("lna", 24)),
        "vga": int(saved.get("vga", 24)),
        "amp": bool(saved.get("amp", False)),
    }
    save_config(next_cfg, config_path)
    return next_cfg


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description="One-click HackRF Pro dashboard & live detection launcher")
    parser.add_argument("--config", type=Path, default=DEFAULT_CONFIG_PATH, help="Saved config JSON path")
    parser.add_argument("--quick", action="store_true", help="Skip prompts and use saved config immediately")
    parser.add_argument("--url", help="Override main server URL")
    parser.add_argument("--token", help="Override RF_INGEST_TOKEN")
    parser.add_argument("--local-server", action="store_true", help="Start local rf_backend on port 8000")
    parser.add_argument("--replay", action="store_true", help="Replay corner-active-01 ZIP instead of live HackRF")
    parser.add_argument("--baseline-zip", type=Path, help="Load baseline immediately from a measured_v2 ZIP")
    parser.add_argument("--no-browser", action="store_true", help="Do not open browser automatically")
    args = parser.parse_args(argv)

    if args.quick or args.url or args.local_server or args.replay:
        saved = load_saved_config(args.config)
        mode = "3" if args.local_server else ("2" if args.replay else str(saved.get("launch_mode", "1")))
        url = normalize_url(
            args.url
            or ("http://127.0.0.1:8000" if mode == "3" else "")
            or saved.get("server_url")
            or default_server_url_from_repo()
            or "http://127.0.0.1:8000"
        )
        cfg = {
            "launch_mode": mode,
            "server_url": url,
            "dashboard_url": normalize_url(saved.get("dashboard_url") or url),
            "ingest_token": args.token or saved.get("ingest_token") or os.getenv("RF_INGEST_TOKEN") or "",
            "zone": saved.get("zone") or "classroom",
            "sensor_id": saved.get("sensor_id") or "hackrf-pro-01",
            "window": int(saved.get("window", 10)),
            "baseline_windows": int(saved.get("baseline_windows", 6)),
            "lna": int(saved.get("lna", 24)),
            "vga": int(saved.get("vga", 24)),
            "amp": bool(saved.get("amp", False)),
        }
    else:
        cfg = interactive_setup(args.config)

    local_proc: subprocess.Popen[bytes] | None = None
    try:
        if cfg["launch_mode"] == "3":
            db_path = REPO_ROOT / "artifacts" / "hackrf_local_demo.sqlite3"
            db_path.parent.mkdir(parents=True, exist_ok=True)
            print("\n[1/3] 로컬 백엔드 서버 시작 중...", flush=True)
            local_proc = start_local_backend(8000, db_path)
            lan_ip = detect_lan_ip()
            print(f"  -> 감독관 폰 앱에 입력할 서버 주소: {lan_ip}:8000", flush=True)

        print(f"\n[1/3] 서버 연결 확인 중: {cfg['server_url']}", flush=True)
        ok, detail = wait_for_server(cfg["server_url"], timeout_s=12.0 if local_proc else 5.0)
        if not ok:
            print(f"[오류] 서버({cfg['server_url']})에 연결할 수 없습니다: {detail}", flush=True)
            return 1
        print(f"  -> 서버 연결 성공! (X-RF-Event-Source={detail})", flush=True)

        if not args.no_browser:
            print(f"[2/3] 웹 대시보드 열기: {cfg['dashboard_url']}", flush=True)
            webbrowser.open(cfg["dashboard_url"])

        if cfg["launch_mode"] == "2":
            print("[3/3] 실측 corner-active-01 ZIP 리플레이 전송 시작...", flush=True)
            archive = next((THIS_DIR / "measured_v2").glob("*corner-active-01*.zip"))
            sess = load_zip_file(archive)
            headers = {"Authorization": f"Bearer {cfg['ingest_token']}"} if cfg["ingest_token"] else {}
            with httpx.Client(base_url=cfg["server_url"], headers=headers, trust_env=False, timeout=5.0) as client:
                summary = replay_session_to_backend(
                    client,
                    sess,
                    baseline_windows=8,
                    interval=1.0,
                    mode="REPLAY",
                    end_session=True,
                )
            print(f"\n리플레이 완료: {summary}", flush=True)
            return 0

        print("[3/3] HackRF Pro 실시간 스펙트럼 탐지 시작 (중단: Ctrl+C)\n", flush=True)
        live_args = argparse.Namespace(
            url=cfg["server_url"],
            token=cfg["ingest_token"] or None,
            zone=cfg["zone"],
            sensor_id=cfg["sensor_id"],
            display_name=f"HackRF 실시간 ({cfg['zone']})",
            session_id=None,
            window=cfg["window"],
            baseline_windows=cfg["baseline_windows"],
            baseline_zip=args.baseline_zip,
            lna=cfg["lna"],
            vga=cfg["vga"],
            amp=cfg["amp"],
            max_windows=0,
            end_session=True,
            sweep_bin=None,
        )
        run_live_stream(live_args)
        return 0
    finally:
        if local_proc is not None and local_proc.poll() is None:
            local_proc.terminate()
            try:
                local_proc.wait(timeout=3)
            except subprocess.TimeoutExpired:
                local_proc.kill()


if __name__ == "__main__":
    raise SystemExit(main())
