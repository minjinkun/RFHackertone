from dataclasses import replace
from datetime import timedelta

import numpy as np
import pytest

from rfhackertone.model.cli import build_parser
from rfhackertone.model.delivery import live_frames
from rfhackertone.model.demo import demo_data
from rfhackertone.model.pipeline import frames
from rfhackertone.model.registry import ChannelModelRegistry

lstm = pytest.importorskip("rfhackertone.model.lstm", exc_type=ImportError)


def test_lstm_history_is_causal_and_local():
    data, _ = demo_data()
    rows = data[::2][:16]
    x = lstm.sequences(rows)
    np.testing.assert_equal(x[:6], lstm.sequences(rows[:6]))
    np.testing.assert_equal(x[-1, :, :-1], [r.features for r in rows[-12:]])
    assert x[:, :, -1].sum(axis=1).tolist() == list(range(1, 13)) + [12] * 4
    history = {}
    lstm.sequences(rows[:2], history)
    for row in (data[5], replace(rows[2], session_id="other"), rows[4]):
        assert lstm.sequences([row], history)[0, :, -1].sum() == 1
    with pytest.raises(ValueError, match="increase"):
        lstm.sequences([rows[4]], history)
    assert lstm.sequences(rows[:3:2], stride=2)[-1, :, -1].sum() == 2


def test_lstm_fit_save_score_and_stream(tmp_path, monkeypatch):
    monkeypatch.setattr(lstm, "EPOCHS", 2)
    args = build_parser().parse_args(["train", "input", "output", "--candidate", "lstm"])
    data, test = demo_data()
    registry = ChannelModelRegistry(candidate=args.candidate).fit(data[:160])
    path = tmp_path / "lstm.joblib"
    registry.save(path)
    loaded = ChannelModelRegistry.load(path)
    for key, model in loaded.detectors.items():
        assert not model.network.training
        assert len(model.reference) == loaded.training_summary[key].calibration_windows
        assert np.isfinite(model.losses).all()
    rows = test[:60] + [
        replace(r, timestamp=r.timestamp + timedelta(seconds=10)) for r in test[60:100]
    ]
    batch = list(frames((w for w, _ in registry.score_batch(rows)), registry.policy))
    assert list(live_frames(loaded, rows)) == batch
    assert list(live_frames(loaded, rows)) == batch
    assert batch[30].interrupted
    assert loaded.score(rows[0]).anomaly_score == batch[0].updates[0][0].score
