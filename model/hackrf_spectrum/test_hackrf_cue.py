from __future__ import annotations

from pathlib import Path

from hackrf_cue_model import (
    SpectralCueDetector,
    eval_v2_feature_comparison,
    load_zip_file,
)

BASE = Path(__file__).resolve().parent
V2_DIR = BASE / "measured_v2"


def test_real_v2_active_hotspots_achieve_clean_detection_and_ch6_cue() -> None:
    zips = sorted(V2_DIR.glob("*.zip"))
    assert len(zips) >= 3
    sessions = [load_zip_file(z) for z in zips]
    results = {r["zone_id"]: r for r in eval_v2_feature_comparison(sessions)}

    for zone in ("middle-active-01", "corner-active-01"):
        item = results[zone]
        v2 = item["methods"]["v2_p95_occ_ml"]
        leg = item["methods"]["legacy_mean_rule"]
        assert v2["normal_fp"] == 0
        assert v2["detected"] is True
        assert v2["delay_seconds"] == 20
        assert abs(v2["cue_top_channel"] - 6) <= 1
        assert v2["auroc"] > leg["auroc"]

    corner_v2 = results["corner-active-01"]["methods"]["v2_p95_occ_ml"]
    assert corner_v2["auroc"] == 1.0
    assert corner_v2["cue_top_channel"] == 6
    assert corner_v2["esp32_command"] == "CH 6"


def test_real_v2_connected_bt_detected_as_wideband_fhss() -> None:
    bt_zip = next(V2_DIR.glob("*back-BLE-01*.zip"))
    sess = load_zip_file(bt_zip)
    off_rows = [r for r in sess.rows if r["phase"] == "HOTSPOT_OFF"]
    on_rows = [r for r in sess.rows if r["phase"] == "HOTSPOT_ON"]

    det = SpectralCueDetector(use_v2_features=True)
    det.fit_baseline(off_rows[:8])
    off_res = [det.score_window(r) for r in off_rows[8:]]
    det.reset_state()
    on_res = [det.score_window(r) for r in on_rows]

    assert not any(r.is_alert for r in off_res)
    assert any(r.is_alert for r in on_res)
    assert any(r.signal_class == "WIDEBAND_FHSS_CANDIDATE" for r in on_res)
