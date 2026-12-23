import json
from threading import Barrier
from zipfile import ZipFile

import numpy as np
import pytest

from location.evaluate import V2, evaluate
from location.replay import BASELINE_WINDOWS, alerts, parallel_windows, spectra
from model.hackrf_spectrum.hackrf_cue_model import CHANNEL_MASKS, SpectralCueDetector
from rfhackertone.location.hackrf import RoomBoundary


def sweep(rise=0.0):
    power = np.full(84, -60.0)
    power[CHANNEL_MASKS[6]] += rise
    return {
        "session_id": "same-receiver",
        "first_mhz": 2400,
        "bin_width_mhz": 1,
        "window_seconds": 10,
        "batches": 10,
        "min_samples_per_bin": 200,
        "mean_relative_db": power.tolist(),
    }


def test_only_spectrum_contrast_matters():
    boundary = RoomBoundary([sweep()] * BASELINE_WINDOWS, CHANNEL_MASKS)
    strong = sweep(8)
    weak = sweep(1)
    assert boundary.classify(strong) == "INSIDE"
    assert boundary.classify(weak) == "OUTSIDE"
    assert boundary.classify(dict(strong, target_location="OUTSIDE", zone_id="hall")) == "INSIDE"
    assert boundary.classify(dict(weak, phase="HOTSPOT_ON", target_location="INSIDE")) == "OUTSIDE"
    boosted = dict(weak, mean_relative_db=np.array(weak["mean_relative_db"]) + 12)
    assert boundary.contrast_db(boosted) == pytest.approx(boundary.contrast_db(weak))
    assert RoomBoundary([strong] * BASELINE_WINDOWS, CHANNEL_MASKS).contrast_db(strong) == 0


def test_v2_uses_p95_when_mean_is_weak():
    quiet = dict(sweep(), p95_relative_db=sweep()["mean_relative_db"])
    burst = dict(sweep(1), p95_relative_db=sweep(8)["mean_relative_db"])
    assert RoomBoundary([quiet] * BASELINE_WINDOWS, CHANNEL_MASKS).classify(burst) == "INSIDE"


def continuous(channel, mean, peak, spread, p95=6.0):
    band = CHANNEL_MASKS[channel].astype(float)
    return dict(
        sweep(),
        batches=60,
        min_samples_per_bin=1215,
        mean_relative_db=(-60 + band * mean).tolist(),
        p95_relative_db=(-50 + band * p95).tolist(),
        peak_relative_db=(-30 + band * peak).tolist(),
        std_relative_db=(5 + band * spread).tolist(),
    )


@pytest.mark.parametrize("channel", [1, 6, 11, 13])
def test_knn_uses_shape_not_channel_label_or_common_gain(channel):
    background = continuous(1, 0, 0, 0, 0)
    boundary = RoomBoundary([background] * BASELINE_WINDOWS, CHANNEL_MASKS)
    inside = continuous(channel, 1.5, 0.5, 0.6)
    outside = continuous(channel, 6, 3, 1.4)
    assert boundary.contrast_db(outside) >= 2.09
    assert boundary.classify(inside) == "INSIDE"
    assert boundary.classify(outside) == "OUTSIDE"
    assert boundary.features(inside)[1] == pytest.approx([2.5, 0.6])
    assert boundary.features(outside)[1] == pytest.approx([9, 1.4])
    for key in ("mean_relative_db", "peak_relative_db", "p95_relative_db"):
        outside[key] = np.array(outside[key]) + 8
    outside.update(phase="HOTSPOT_OFF", zone_id="door-in", target_location="INSIDE", window_id=0)
    assert boundary.features(outside)[1] == pytest.approx([9, 1.4])
    assert boundary.classify(outside) == "OUTSIDE"
    assert boundary.classify(background) == "OUTSIDE"


def test_old_sampling_profile_and_malformed_continuous_spectra():
    background = continuous(1, 0, 0, 0, 0)
    outside = continuous(6, 6, 3, 1.4)
    legacy = dict(background, min_samples_per_bin=200)
    old = RoomBoundary([legacy] * BASELINE_WINDOWS, CHANNEL_MASKS)
    assert old.classify(dict(outside, min_samples_per_bin=200)) == "INSIDE"
    fresh = RoomBoundary([background] * BASELINE_WINDOWS, CHANNEL_MASKS)
    assert fresh.classify(outside) == "OUTSIDE"
    for field in ("peak_relative_db", "std_relative_db"):
        with pytest.raises(ValueError):
            fresh.classify({k: v for k, v in outside.items() if k != field})
        with pytest.raises(ValueError):
            fresh.classify(outside | {field: [float("nan")] * 84})


@pytest.mark.parametrize(
    "change",
    [
        {"session_id": "other"},
        {"first_mhz": 5150},
        {"min_samples_per_bin": 0},
        {"mean_relative_db": [0] * 83},
        {"mean_relative_db": [None] * 84},
        {"mean_relative_db": [np.inf] * 84},
        {"p95_relative_db": [0] * 84},
    ],
)
def test_invalid_input_is_never_a_side(change):
    boundary = RoomBoundary([sweep()] * BASELINE_WINDOWS, CHANNEL_MASKS)
    with pytest.raises(ValueError):
        boundary.classify(sweep() | change)


def test_archive_does_not_need_location_or_device_files(tmp_path):
    capture = tmp_path / "hall.zip"
    with ZipFile(capture, "w") as archive:
        archive.writestr("spectrum.jsonl", json.dumps(dict(sweep(), window_id=1)))
        archive.writestr("features.jsonl", "not a device record")
        archive.writestr("manifest.json", "not a manifest")
    assert spectra(capture) == [dict(sweep(), window_id=1)]


@pytest.mark.parametrize("session, window", [("same-receiver", 1), ("elsewhere", 2)])
def test_inconsistent_capture_is_rejected(tmp_path, session, window):
    capture = tmp_path / "mixed.zip"
    first = dict(sweep(), window_id=1)
    second = dict(sweep(), window_id=window, session_id=session)
    with ZipFile(capture, "w") as archive:
        archive.writestr("spectrum.jsonl", json.dumps(first) + "\n" + json.dumps(second))
    with pytest.raises(ValueError):
        spectra(capture)


def test_must_load_indexed_hall_recording(tmp_path):
    (tmp_path / "index.csv").write_text("file,session_id,v1_role\nhall.zip,1,challenge\n")
    with pytest.raises(FileNotFoundError, match="hall.zip"):
        evaluate(tmp_path)


def test_cannot_take_a_future_background():
    rows = spectra(next(V2.glob("*corner-active-01*.zip")))
    rows[0]["phase"] = "HOTSPOT_ON"
    with pytest.raises(ValueError):
        list(alerts(rows))


def test_parallel_branches_overlap_and_join_the_same_live_window(monkeypatch):
    rows = [dict(r, phase="LIVE") for r in spectra(next(V2.glob("*middle-active-01*.zip")))]
    baseline, stream = rows[:6], rows[6:]
    original = SpectralCueDetector()
    original.fit_baseline(baseline)
    boundary = RoomBoundary(baseline, CHANNEL_MASKS)
    expected = []
    for row in stream:
        cue = original.score_window(row)
        expected.append((cue, boundary.classify(row) if cue.is_alert else None))

    both = Barrier(2, timeout=3)
    score_window = SpectralCueDetector.score_window
    classify = RoomBoundary.classify

    def anomaly(self, row):
        both.wait()
        return score_window(self, row)

    def room_side(self, row):
        both.wait()
        return classify(self, row)

    monkeypatch.setattr(SpectralCueDetector, "score_window", anomaly)
    monkeypatch.setattr(RoomBoundary, "classify", room_side)
    source = iter(stream)
    parallel = parallel_windows(baseline, source)
    assert next(parallel) == expected[0]
    assert list(parallel) == expected[1:]
    assert any(side is None for _, side in expected)
    assert any(side is not None for _, side in expected)


@pytest.mark.parametrize("name", ["middle-active-01", "corner-active-01", "back-BLE-01"])
def test_exactly_one_decision_per_original_alert_without_future_data(name):
    rows = spectra(next(V2.glob(f"*{name}*.zip")))
    detector = SpectralCueDetector()
    detector.fit_baseline(rows[:BASELINE_WINDOWS])
    expected = [c.window_id for c in detector.score_windows(rows[BASELINE_WINDOWS:]) if c.is_alert]
    result = list(alerts(rows))
    assert expected and [window for window, _ in result] == expected
    assert all(side in {"INSIDE", "OUTSIDE"} for _, side in result)
    assert list(alerts(rows[:BASELINE_WINDOWS])) == []
    assert list(alerts(rows[: expected[0] + 1])) == result[:1]
