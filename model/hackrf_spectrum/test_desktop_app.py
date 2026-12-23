from __future__ import annotations

import socket
import threading
import time
from concurrent.futures import ThreadPoolExecutor
from contextlib import contextmanager
from dataclasses import replace
from pathlib import Path

import httpx
import pytest
from desktop_app import (
    CHANNEL_MASKS,
    RoomBoundary,
    RuntimeConfig,
    StdlibBackendPublisher,
    load_runtime_config,
    login_to_server,
    logout_from_server,
    probe_server,
    process_window,
    save_runtime_config,
    verify_token,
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


def test_login_to_server_and_publish_with_issued_token(tmp_path: Path) -> None:
    corner = load_zip_file(next(V2_DIR.glob("*corner-active-01*.zip")))
    off_rows = [r for r in corner.rows if r["phase"] == "HOTSPOT_OFF"]
    det = SpectralCueDetector(use_v2_features=True)
    det.fit_baseline(off_rows[:8])

    with live_backend(tmp_path, event_source="model", token="different-static-tok") as (url, _):
        with pytest.raises(RuntimeError):
            login_to_server(url, "admin", "bad-pw")

        info = login_to_server(url, "admin", "1234")
        assert info["username"] == "admin"
        assert info["role"] == "ADMIN"
        issued = info["token"]
        assert verify_token(url, issued) == {"username": "admin", "role": "ADMIN"}

        pub = StdlibBackendPublisher(
            url,
            token=issued,
            session_id="pe-auth-01",
            display_name="HackRF PE Auth Test",
            mode="LIVE",
        )
        row = corner.rows[8]
        pub.publish_window(row, det.score_window(row), base_p95=det._base_p95, base_occ=det._base_occ)
        assert pub.totals["predictions"] == 1
        pub.finish()

        logout_from_server(url, issued)
        assert verify_token(url, issued) is None


def _sweep(index: int, side: str | None) -> dict:
    """Synthetic 10 s input. Both sides use the same channel, score and LIVE metadata."""
    band = CHANNEL_MASKS[6].astype(float) * (side is not None)
    level, peak, spread = (1.5, 0.5, 0.6) if side == "INSIDE" else (6, 3, 1.4)
    return {
        "timestamp": f"2026-01-01T00:00:{index:02}Z",
        "window_id": index,
        "session_id": "desktop-test",
        "phase": "LIVE",
        "first_mhz": 2400,
        "bin_width_mhz": 1,
        "window_seconds": 10,
        "batches": 60,
        "min_samples_per_bin": 1216,
        "mean_relative_db": (-60 + band * level).tolist(),
        "peak_relative_db": (-30 + band * peak).tolist(),
        "std_relative_db": (5 + band * spread).tolist(),
        "p95_relative_db": (-50 + band * 6).tolist(),
        "occupancy_6db": (0.1 + band * 0.03).tolist(),
    }


@pytest.mark.parametrize("source", ["model", "derive"])
def test_pe_filters_outside_before_mobile_event(tmp_path: Path, source: str) -> None:
    baseline = [_sweep(i, None) for i in range(6)]
    det = SpectralCueDetector()
    det.fit_baseline(baseline)
    boundary = RoomBoundary(baseline, CHANNEL_MASKS)
    with (
        live_backend(tmp_path, event_source=source) as (url, token),
        httpx.Client(
            base_url=url, headers={"Authorization": f"Bearer {token}"}, trust_env=False
        ) as phone,
        ThreadPoolExecutor(max_workers=1) as worker,
    ):
        pub = StdlibBackendPublisher(url, token=token, session_id="pe", display_name="PE")
        event_ids = []
        signals = ["OUTSIDE", "OUTSIDE", "INSIDE", "OUTSIDE", "INSIDE", "OUTSIDE", None, None]
        for i, target in enumerate(signals, 6):
            result = process_window(_sweep(i, target), det, boundary, worker, pub)
            assert result["send_status"] == "서버 전송 성공"
            assert result["cue"].is_alert == (6 < i < 13)
            if i == 12:
                # The detector holds the preceding outside alert for this quiet window.
                assert result["cue"].signal_class == "WIDEBAND_FHSS_CANDIDATE"
                assert result["side"] == "OUTSIDE"
            else:
                assert result["side"] == (target if i > 6 else None)
            snap = phone.get("/api/v1/dashboard/snapshot").raise_for_status().json()
            assert len(snap["score_history"]) == i - 5
            if target:
                assert snap["score_history"][-1]["anomaly_score"] > 0.5
            if target == "INSIDE":
                (event,) = snap["active_events"]
                assert event["state"] == result["rf_state"] == "ALERT"
                assert any(code.endswith("ROOM_INSIDE") for code in event["reason_codes"])
                if source == "model":
                    assert "ch6" in event["location_hint"] and "INSIDE" in event["explanation"]
                event_ids.append(event["event_id"])
            else:
                assert snap["active_events"] == []
                if i > 6:
                    assert result["rf_state"] == "NORMAL"
                if i == 9:
                    assert snap["recent_events"][0]["event_id"] == event_ids[0]
        assert len(set(event_ids)) == 2
        # A separate FHSS cue must still reach the phone and close when the band changes.
        ble = replace(result["cue"], signal_class="WIDEBAND_FHSS_CANDIDATE")
        assert pub.publish_window(_sweep(14, None), ble) == "ALERT"
        assert len(phone.get("/api/v1/dashboard/snapshot").json()["active_events"]) == 1
        assert pub.publish_window(_sweep(15, None), result["cue"]) == "NORMAL"
        assert phone.get("/api/v1/dashboard/snapshot").json()["active_events"] == []
        pub.finish()


@pytest.mark.parametrize("seconds", [5, 10])
def test_pe_keeps_local_decision_when_server_is_unavailable(monkeypatch, seconds):
    def offline(*args, **kwargs):
        raise RuntimeError("offline")

    pub = StdlibBackendPublisher("http://localhost", session_id="pe", display_name="PE")
    monkeypatch.setattr(pub, "publish_window", offline)
    baseline = [dict(_sweep(i, None), window_seconds=seconds) for i in range(6)]
    det = SpectralCueDetector()
    det.fit_baseline(baseline)
    room = RoomBoundary(baseline, CHANNEL_MASKS) if seconds == 10 else None
    with ThreadPoolExecutor(max_workers=1) as worker:
        for i in (6, 7):
            row = dict(_sweep(i, "OUTSIDE"), window_seconds=seconds)
            result = process_window(row, det, room, worker, pub)
    assert result["cue"].is_alert
    assert result["side"] == ("OUTSIDE" if seconds == 10 else None)
    assert result["rf_state"] == ("NORMAL" if seconds == 10 else "ALERT")
    assert "offline" in result["send_status"]
