from __future__ import annotations

import csv
import json
from dataclasses import replace
from xml.etree import ElementTree

import numpy as np
import pytest

from rfhackertone.model.benchmark import METHODS, benchmark
from rfhackertone.model.candidates import build_candidate
from rfhackertone.model.cli import main
from rfhackertone.model.demo import demo_data


def test_prespecified_limits_and_dynamic_scale():
    x = np.zeros((50, 9))
    x[:, 0] = -50
    x[:, 3] = 0.7
    x[:, 6] = 15
    fixed = build_candidate("fixed").fit(x, x)
    sample = x[:4].copy()
    sample[1, 0] += 0.1
    sample[2, 3] += 0.01
    sample[3, 6] += 1
    assert fixed.score_samples(sample).tolist() == [0, 1, 1, 1]
    z = build_candidate("zscore").fit(x, x)
    assert z.score_samples(x[:1])[0] == 0.5
    assert z.explain(sample[3:])[0].strongest_features[0] == "burst_count"
    assert z.score_samples(sample[3:])[0] == 1


def test_demo_reports_counts_and_excludes_unqualified_comparison(tmp_path):
    assert main(["benchmark", "--demo", "--output-dir", str(tmp_path)]) == 0
    report = json.loads((tmp_path / "comparison.json").read_text())
    assert report["source"] == "synthetic"
    assert report["recall_delta_pp"] is None
    with (tmp_path / "comparison.csv").open(encoding="utf-8-sig") as f:
        rows = list(csv.DictReader(f))
    assert [r["method"] for r in rows] == list(METHODS)
    assert sum(r["development_pick"] == "True" for r in rows) == 2
    assert all(int(r["test_episodes"]) == 20 for r in rows)
    assert all(float(r["test_monitored_hours"]) == pytest.approx(600 / 3600) for r in rows)
    for filename in ("comparison.svg", "scenarios.svg"):
        root = ElementTree.parse(tmp_path / filename).getroot()
        assert "합성 데이터" in "".join(root.itertext())


def test_held_out_outcomes_never_change_picks_or_policy():
    dev, test = demo_data()
    clean = [r for r in test if r.phase != "VALIDATION_NORMAL" or r.timestamp < test[400].timestamp]
    initial = benchmark(dev, clean, source="synthetic", require_multiple=True)
    # Leave development data intact and turn every normal test observation into a high score.
    noisy = [
        replace(r, features=(-20, -10, -80, 0.99, 0.99, 0.1, 50, 1, 22))
        if r.phase == "VALIDATION_NORMAL"
        else r
        for r in clean
    ]
    failed = benchmark(dev, noisy, source="synthetic", require_multiple=True)
    assert initial.recall_delta_pp is not None and failed.recall_delta_pp is None
    for first, second in zip(initial.results, failed.results, strict=True):
        assert first.development == second.development
        assert first.representative == second.representative
        assert first.development.threshold_search.policy.require_multiple
        assert first.test.episodes == second.test.episodes
        assert all(e.delay_seconds is None for e in first.test.episodes if e.scenario == "brief")
    assert failed.results[0].test.normal.alert_entries == 1


def test_prevent_overlap_unlabeled_tests_and_fake_measured_demo():
    dev, test = demo_data()
    with pytest.raises(ValueError, match="without overlap"):
        benchmark(dev, dev, source="synthetic")
    with pytest.raises(ValueError, match="INJECTED_ANOMALY"):
        benchmark(dev, [r for r in test if r.phase == "VALIDATION_NORMAL"], source="synthetic")
    with pytest.raises(ValueError, match="disagree"):
        benchmark(dev, [replace(test[0], scenario="mismatch"), *test[1:]], source="synthetic")
    with pytest.raises(SystemExit):
        main(["benchmark", "--demo", "--source", "real"])
