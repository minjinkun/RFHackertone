import numpy as np
import pytest

from rfhackertone.model.signal_replay import SIGNALS, clip_starts, compare, mix


def test_power_addition_keeps_original_intact():
    original = np.full((3, 128), -105.0, dtype=np.float32)
    result = mix(original, 64, -105)
    assert result[0, 64] == pytest.approx(-105 + 10 * np.log10(2))
    assert result[0, 0] == -105
    assert np.all(original == -105)
    assert np.all(result >= original)


def test_runs_and_pulses():
    assert list(clip_starts([*range(59), *range(60, 120), *range(130, 280)])) == [60, 130]
    periodic, pulse = SIGNALS[-2:]
    assert [i for i in range(-1, 22) if periodic.active(i)] == [0, 4, 8, 12, 16]
    assert [i for i in range(-1, 22) if pulse.active(i)] == [0]


def test_exclude_preexisting_and_control_alerts():
    clean = {"pre_alert": False, "delay_s": None, "watch_or_higher": False}
    hit = dict(clean, delay_s=8, watch_or_higher=True)
    result = compare([clean, dict(clean, pre_alert=True), hit, clean], [hit, hit, hit, clean])
    assert result["eligible_pairs"] == 2
    assert result["new_alerts"] == 1
    assert result["median_delay_s"] == 8


def test_sensitivity_uses_different_runs_from_main_comparison():
    from rfhackertone.model.sensitivity import other_starts

    seconds = [*range(41), *range(50, 92), *range(100, 159), *range(200, 260)]
    assert list(clip_starts(seconds)) == [200]
    assert list(other_starts(seconds)) == [50, 100]
