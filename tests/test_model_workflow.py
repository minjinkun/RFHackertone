"""Synthetic contract-to-dashboard replay, including the production CLI entry point."""

from __future__ import annotations

import json
from datetime import UTC, datetime, timedelta
from pathlib import Path

import numpy as np
import pytest
from jsonschema import Draft202012Validator, FormatChecker

from rfhackertone.model.candidates import CANDIDATE_NAMES, build_candidate
from rfhackertone.model.cli import main
from rfhackertone.model.dataset import FeatureValidationError, load_jsonl, parse_record
from rfhackertone.model.evaluation import assess, compare_candidates
from rfhackertone.model.registry import ChannelModelRegistry

ROOT = Path(__file__).resolve().parents[1] / "contracts"
EXAMPLE = json.loads((ROOT / "examples/model.feature-windows.jsonl").read_text().splitlines()[0])


def sample(phase, i, sensor="a"):
    truth = "ANOMALY" if phase == "INJECTED_ANOMALY" else "NORMAL"
    features = EXAMPLE["features"].copy()
    if truth == "ANOMALY":
        features.update(occupancy_ratio=0.8, active_bin_ratio=0.9, burst_count=13)
    return dict(
        EXAMPLE,
        sample_id=f"{phase}-{sensor}-{i}",
        sensor_id=sensor,
        timestamp=(datetime(2026, 1, 1, tzinfo=UTC) + timedelta(seconds=i)).isoformat(),
        features=features,
        collection={
            "session_id": f"test-{phase}",
            "phase": phase,
            "ground_truth": truth,
            "scenario": "synthetic",
        },
    )


def write(path, phases, sensors=("a",)):
    rows = [
        sample(phase, i, sensor)
        for phase, offset, n in phases
        for i in range(offset, offset + n)
        for sensor in sensors
    ]
    path.write_text("".join(json.dumps(r) + "\n" for r in rows), encoding="utf-8")
    return load_jsonl(path)


@pytest.mark.parametrize("name", CANDIDATE_NAMES)
def test_constant_normal_windows_are_not_anomalies(name):
    rows = np.ones((40, 9))
    detector = build_candidate(name).fit(rows, rows)
    assert detector.score_samples(rows[:1])[0] == pytest.approx(0.5)


def test_strict_input():
    for raw in (
        [],
        dict(EXAMPLE, extra=0),
        dict(EXAMPLE, band=dict(EXAMPLE["band"], end_mhz=float("inf"))),
    ):
        with pytest.raises(FeatureValidationError):
            parse_record(raw)


def test_workflow(tmp_path):
    source = tmp_path / "dev.jsonl"
    selection = write(
        source,
        [
            ("BASELINE_EMPTY", 0, 60),
            ("BASELINE_PRE_EXAM", 100, 60),
            ("VALIDATION_NORMAL", 200, 80),
            ("INJECTED_ANOMALY", 300, 20),
        ],
        ("a", "b"),
    )
    artifact = tmp_path / "best.joblib"
    report = tmp_path / "reports" / "evaluation.json"
    assert (
        main(
            [
                "evaluate",
                str(source),
                "--baselines",
                "empty",
                "pre_exam",
                "pooled",
                "--candidates",
                "robust",
                "--output",
                str(report),
                "--save-best",
                str(artifact),
            ]
        )
        == 0
    )
    results = json.loads(report.read_text())
    assert len(results["candidates"]) == 6
    loaded = ChannelModelRegistry.load(artifact)
    assert loaded.policy.alert == results["recommended_policy"]["alert"] == 0.9
    assert loaded.candidate == "robust"
    assert loaded.training_summary["a", "wifi-2g"].training_windows == 44
    with pytest.raises(ValueError, match="must follow model selection"):
        assess(loaded, selection)
    holdout = tmp_path / "test.jsonl"
    write(
        holdout,
        [
            ("VALIDATION_NORMAL", 500, 60),
            ("INJECTED_ANOMALY", 700, 20),
            ("INJECTED_ANOMALY", 850, 2),
        ],
        ("a", "b"),
    )
    assert main(["assess", str(artifact), str(holdout), "--output", str(report)]) == 0
    result = json.loads(report.read_text())
    assert result["normal"]["alert_entries"] == 0
    assert result["event_recall"] == 0.5
    assert result["mean_delay_seconds"] == 7
    assert result["episodes"][1]["delay_seconds"] is None
    stream = tmp_path / "stream.jsonl"
    assert (
        main(["events", str(artifact), str(holdout), "--output", str(stream), "--end-session"]) == 0
    )
    validator = Draft202012Validator(
        json.loads((ROOT / "dashboard.stream-message.schema.json").read_text()),
        format_checker=FormatChecker(),
    )
    messages = [json.loads(line) for line in stream.read_text().splitlines()]
    for m in messages:
        validator.validate(m)
    assert {m["type"] for m in messages} == {"score_update", "event_upsert", "event_closed"}
    event = next(m["payload"] for m in messages if m["type"] == "event_upsert")
    assert event["state"] == "ALERT"
    assert event["evidence"][-1]["baseline"] is not None


def test_disjoint_sensors_cannot_validate_strict_policy(tmp_path):
    rows = write(tmp_path / "dev.jsonl", [("BASELINE_EMPTY", 0, 60)], ("a", "b"))
    # Both halves have two sensors but only one is running at any point.
    for offset, sensor in [(100, "a"), (130, "b"), (160, "a"), (190, "b")]:
        rows.extend(
            parse_record(sample("VALIDATION_NORMAL", offset + i, sensor)) for i in range(20)
        )
    report = compare_candidates(rows, candidate_names=["robust"])
    assert len(report.candidates) == 1
    assert not report.candidates[0].threshold_search.policy.require_multiple


def test_short_validation_cannot_demonstrate_zero_false_alerts(tmp_path):
    phases = [
        ("BASELINE_EMPTY", 0, 60),
        ("VALIDATION_NORMAL", 100, 20),
        ("INJECTED_ANOMALY", 200, 20),
    ]
    with pytest.raises(ValueError, match="continuous normal history"):
        compare_candidates(write(tmp_path / "dev.jsonl", phases), candidate_names=["robust"])


def test_no_recommendation_without_measurable_detection(tmp_path):
    dev = tmp_path / "dev.jsonl"
    phases = [("BASELINE_EMPTY", 0, 60), ("VALIDATION_NORMAL", 100, 80)]
    for extra in ([], [("INJECTED_ANOMALY", 200, 4)]):
        rows = write(dev, phases + extra)
        report = compare_candidates(rows, candidate_names=["robust"])
        assert report.recommended_candidate is None
    with pytest.raises(ValueError, match="without overlap"):
        compare_candidates(
            write(dev, [("BASELINE_EMPTY", 0, 60), ("VALIDATION_NORMAL", 59, 80)]),
            candidate_names=["robust"],
        )


@pytest.mark.parametrize("candidate", ["lof", "one_class_svm"])
def test_novelty_artifact_score(tmp_path, candidate):
    source = tmp_path / "data.jsonl"
    write(source, [("BASELINE_EMPTY", 0, 60)])
    artifact = tmp_path / "model.joblib"
    assert main(["train", str(source), str(artifact), "--candidate", candidate]) == 0
    output = tmp_path / "scores.jsonl"
    assert main(["score", str(artifact), str(source), "--output", str(output)]) == 0
    assert all(json.loads(line)["state"] == "NORMAL" for line in output.read_text().splitlines())
