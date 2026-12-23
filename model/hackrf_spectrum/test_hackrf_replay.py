from __future__ import annotations

from pathlib import Path

import httpx
import pytest

from hackrf_cue_model import SpectralCueDetector, load_zip_file
from live_to_backend import (
    BackendCuePublisher,
    find_hackrf_sweep,
    load_saved_config,
    save_config,
)
from replay_to_backend import replay_session_to_backend
from start_demo import normalize_url

BASE = Path(__file__).resolve().parent
V2_DIR = BASE / "measured_v2"


@pytest.fixture()
def backend_client(tmp_path: Path):
    testclient_mod = pytest.importorskip("fastapi.testclient")
    rf_backend_app = pytest.importorskip("rf_backend.app")
    rf_backend_cfg = pytest.importorskip("rf_backend.config")
    cfg = rf_backend_cfg.Settings(
        db_path=tmp_path / "dashboard.db",
        training_db_path=tmp_path / "training.db",
        event_source="model",
        ingest_token="test-ingest-token",
    )
    app = rf_backend_app.create_app(cfg)
    with testclient_mod.TestClient(app, headers={"Authorization": "Bearer test-ingest-token"}) as client:
        yield client


def test_corner_active_hotspot_replays_into_b_backend_with_ch6_hint(backend_client: httpx.Client) -> None:
    archive = next(V2_DIR.glob("*corner-active-01*.zip"))
    sess = load_zip_file(archive)

    summary = replay_session_to_backend(
        backend_client,
        sess,
        baseline_windows=8,
        end_session=False,
        session_id_override="e2e-corner-active-01",
    )
    assert summary["eval_off_alerts"] == 0
    assert summary["eval_on_alerts"] >= 4
    assert 6 in summary["cue_channels_on_alert"]
    assert "NARROWBAND_WIFI_CANDIDATE" in summary["signal_classes_on_alert"]

    snap = backend_client.get("/api/v1/dashboard/snapshot").json()
    assert snap["session"]["session_id"] == "e2e-corner-active-01"
    assert snap["session"]["status"] == "RUNNING"
    assert len(snap["active_events"]) == 1
    ev = snap["active_events"][0]
    assert ev["state"] == "ALERT"
    assert "ch6" in ev["explanation"]
    assert ev["location_hint"].startswith("2.4GHz ch6")


def test_connected_bt_replays_into_b_backend_and_closes_cleanly(backend_client: httpx.Client) -> None:
    archive = next(V2_DIR.glob("*back-BLE-01*.zip"))
    sess = load_zip_file(archive)

    summary = replay_session_to_backend(
        backend_client,
        sess,
        baseline_windows=8,
        end_session=True,
        session_id_override="e2e-back-ble-01",
    )
    assert summary["eval_off_alerts"] == 0
    assert summary["eval_on_alerts"] >= 2
    assert "WIDEBAND_FHSS_CANDIDATE" in summary["signal_classes_on_alert"]
    assert summary["status"] == "FINISHED"

    snap = backend_client.get("/api/v1/dashboard/snapshot").json()
    assert snap["session"]["status"] == "FINISHED"
    assert snap["active_events"] == []
    assert len(snap["recent_events"]) == 1
    ev = snap["recent_events"][0]
    assert ev["status"] == "RESOLVED"
    assert "WIDEBAND_FHSS" in ev["reason_codes"]


def test_live_cue_publisher_streams_wifi_and_ble_hints_to_b_backend(backend_client: httpx.Client) -> None:
    corner = load_zip_file(next(V2_DIR.glob("*corner-active-01*.zip")))
    off_rows = [r for r in corner.rows if r["phase"] == "HOTSPOT_OFF"]
    det = SpectralCueDetector(use_v2_features=True)
    det.fit_baseline(off_rows[:8])

    pub = BackendCuePublisher(
        backend_client,
        session_id="live-cue-e2e-01",
        display_name="HackRF 실시간 테스트",
        mode="LIVE",
    )
    states = []
    for row in corner.rows[8:]:
        cue = det.score_window(row)
        states.append(pub.publish_window(row, cue, base_p95=det._base_p95, base_occ=det._base_occ))

    assert "ALERT" in states
    snap = backend_client.get("/api/v1/dashboard/snapshot").json()
    assert snap["session"]["mode"] == "LIVE"
    assert len(snap["active_events"]) == 1
    assert snap["active_events"][0]["location_hint"].startswith("2.4GHz ch6")

    summary = pub.finish()
    assert summary["status"] == "FINISHED"
    snap_after = backend_client.get("/api/v1/dashboard/snapshot").json()
    assert snap_after["active_events"] == []
    assert snap_after["recent_events"][0]["status"] == "RESOLVED"


def test_live_publisher_supports_derive_mode_and_saved_config(tmp_path: Path) -> None:
    testclient_mod = pytest.importorskip("fastapi.testclient")
    rf_backend_app = pytest.importorskip("rf_backend.app")
    rf_backend_cfg = pytest.importorskip("rf_backend.config")
    cfg = rf_backend_cfg.Settings(
        db_path=tmp_path / "derive.db",
        training_db_path=tmp_path / "derive_train.db",
        event_source="derive",
        ingest_token="tok",
    )
    app = rf_backend_app.create_app(cfg)
    corner = load_zip_file(next(V2_DIR.glob("*corner-active-01*.zip")))
    off_rows = [r for r in corner.rows if r["phase"] == "HOTSPOT_OFF"]
    det = SpectralCueDetector(use_v2_features=True)
    det.fit_baseline(off_rows[:8])

    with testclient_mod.TestClient(app, headers={"Authorization": "Bearer tok"}) as client:
        pub = BackendCuePublisher(
            client,
            session_id="live-derive-01",
            display_name="Derive Mode",
            mode="LIVE",
            allow_derive=True,
        )
        for row in corner.rows[8:]:
            cue = det.score_window(row)
            pub.publish_window(row, cue, base_p95=det._base_p95, base_occ=det._base_occ)
        assert pub.event_source == "derive"
        snap = client.get("/api/v1/dashboard/snapshot").json()
        assert len(snap["active_events"]) == 1

    cfg_path = tmp_path / "hackrf_live_config.json"
    save_config({"server_url": normalize_url("192.168.0.10:8000/"), "zone": "room-1"}, cfg_path)
    loaded = load_saved_config(cfg_path)
    assert loaded["server_url"] == "http://192.168.0.10:8000"
    assert loaded["zone"] == "room-1"

    fake_sweep = tmp_path / "hackrf_sweep.exe"
    fake_sweep.write_bytes(b"")
    assert find_hackrf_sweep(fake_sweep) == fake_sweep
