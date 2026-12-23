from __future__ import annotations

import socket
import threading
import time
from contextlib import contextmanager
from pathlib import Path

import pytest

from desktop_app import (
    RuntimeConfig,
    StdlibBackendPublisher,
    load_runtime_config,
    probe_server,
    save_runtime_config,
)
from hackrf_cue_model import SpectralCueDetector, load_zip_file

BASE = Path(__file__).resolve().parent
V2_DIR = BASE / "measured_v2"


@contextmanager
def live_backend(tmp_path: Path, *, event_source: str = "model", token: str = "demo-tok"):
    rf_app = pytest.importorskip("rf_backend.app")
    rf_cfg = pytest.importorskip("rf_backend.config")
    with socket.socket() as probe:
        probe.bind(("127.0.0.1", 0))
        port = probe.getsockname()[1]
    settings = rf_cfg.Settings(
        db_path=str(tmp_path / f"rf_{event_source}.sqlite3"),
        training_db_path=str(tmp_path / f"train_{event_source}.sqlite3"),
        event_source=event_source,
        ingest_token=token,
    )
    server = rf_app.Server(rf_app.create_app(settings), port=port, log_level="error")
    thread = threading.Thread(target=server.run, daemon=True)
    thread.start()
    while not server.started:
        assert thread.is_alive()
        time.sleep(0.01)
    try:
        yield f"http://127.0.0.1:{port}", token
    finally:
        server.should_exit = True
        thread.join(5)


def test_runtime_config_reads_server_txt_and_saved_json(tmp_path: Path) -> None:
    srv_txt = tmp_path / "server.txt"
    srv_txt.write_text("# team main server\nexample.ts.net\nsecret-token\n", encoding="utf-8")
    cfg = load_runtime_config(config_path=tmp_path / "missing.json", server_txt_paths=[srv_txt])
    assert cfg.server_url == "http://example.ts.net"
    assert cfg.ingest_token == "secret-token"

    saved = RuntimeConfig(server_url="https://override.example", ingest_token="tok2", zone="room-301", window_s=5)
    cfg_json = tmp_path / "hackrf_live_config.json"
    save_runtime_config(saved, cfg_json)
    loaded = load_runtime_config(config_path=cfg_json, server_txt_paths=[srv_txt])
    assert loaded.server_url == "https://override.example"
    assert loaded.ingest_token == "tok2"
    assert loaded.zone == "room-301"
    assert loaded.window_s == 5


def test_stdlib_publisher_delivers_live_cues_to_real_http_backend(tmp_path: Path) -> None:
    corner = load_zip_file(next(V2_DIR.glob("*corner-active-01*.zip")))
    off_rows = [r for r in corner.rows if r["phase"] == "HOTSPOT_OFF"]
    det = SpectralCueDetector(use_v2_features=True)
    det.fit_baseline(off_rows[:8])

    with live_backend(tmp_path, event_source="model", token="pe-tok") as (url, tok):
        ok, src, _ = probe_server(url, tok)
        assert ok is True
        assert src == "model"

        pub = StdlibBackendPublisher(
            url,
            token=tok,
            session_id="pe-desktop-01",
            display_name="HackRF PE Test",
            mode="LIVE",
        )
        states = [
            pub.publish_window(row, det.score_window(row), base_p95=det._base_p95, base_occ=det._base_occ)
            for row in corner.rows[8:]
        ]
        assert "ALERT" in states
        assert pub.totals["event_upsert"] >= 1
        pub.finish()
        assert pub.totals["event_closed"] == 1
