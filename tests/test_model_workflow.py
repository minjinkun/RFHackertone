"""Synthetic contract-to-dashboard replay, including the production CLI entry point."""

from __future__ import annotations

import json
import socket
import time
from contextlib import contextmanager
from datetime import UTC, datetime, timedelta
from io import StringIO
from pathlib import Path
from threading import Thread

import httpx
import numpy as np
import pytest
from jsonschema import Draft202012Validator, FormatChecker

from rfhackertone.model.candidates import CANDIDATE_NAMES, build_candidate
from rfhackertone.model.cli import main
from rfhackertone.model.dataset import FeatureValidationError, load_jsonl, parse_record, read_jsonl
from rfhackertone.model.delivery import live_frames
from rfhackertone.model.evaluation import assess, compare_candidates
from rfhackertone.model.pipeline import frames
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
    comparison = tmp_path / "comparison"
    assert (
        main(
            [
                "benchmark",
                str(source),
                str(holdout),
                "--source",
                "synthetic",
                "--output-dir",
                str(comparison),
            ]
        )
        == 0
    )
    paired = json.loads((comparison / "comparison.json").read_text())
    assert len(paired["results"]) == 7
    assert all(len(r["test"]["episodes"]) == 2 for r in paired["results"])
    assert paired["recall_delta_pp"] == 0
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


def test_stdin_matches_replay_and_rejects_late_data(tmp_path):
    registry = ChannelModelRegistry(candidate="robust").fit(
        write(tmp_path / "train", [("BASELINE_EMPTY", 0, 60)], ("a", "b"))
    )
    source = tmp_path / "input"
    rows = write(source, [("INJECTED_ANOMALY", 100, 14)], ("a", "b"))
    expected = list(frames((w for w, _ in registry.score_batch(rows)), registry.policy))
    lines = source.read_text().splitlines()
    assert list(live_frames(registry, read_jsonl(lines, ordered=True))) == expected
    with pytest.raises(FeatureValidationError, match="out of order"):
        list(read_jsonl(reversed(lines), ordered=True))
    registry.save(tmp_path / "model")
    write(source, [("VALIDATION_NORMAL", 100, 5), ("INJECTED_ANOMALY", 200, 5)])
    with pytest.raises(SystemExit):
        main(["send", str(tmp_path / "model"), str(source)])


@contextmanager
def backend_server(db_path, token):
    """Run B on an ephemeral loopback socket when the backend package is installed."""
    pytest.importorskip("rf_backend")
    from rf_backend.app import Server, create_app
    from rf_backend.config import Settings

    cfg = Settings(db_path=str(db_path), event_source="model", ingest_token=token)
    with socket.socket() as sock:
        sock.bind(("127.0.0.1", 0))
        server = Server(create_app(cfg), log_level="error")
        thread = Thread(target=server.run, kwargs={"sockets": [sock]}, daemon=True)
        thread.start()
        try:
            deadline = time.monotonic() + 5
            while not server.started:
                assert thread.is_alive() and time.monotonic() < deadline
                time.sleep(0.01)
            yield f"http://127.0.0.1:{sock.getsockname()[1]}"
        finally:
            server.should_exit = True
            thread.join(5)
            assert not thread.is_alive()


@pytest.mark.parametrize("stdin", [False, True])
def test_cli_to_backend(tmp_path, monkeypatch, stdin):
    token = "test-only"
    monkeypatch.setenv("RF_INGEST_TOKEN", token)
    model = tmp_path / "model"
    registry = ChannelModelRegistry(candidate="robust", model_version="bridge-test").fit(
        write(tmp_path / "train", [("BASELINE_EMPTY", 0, 60)], ("a", "b"))
    )
    registry.save(model)
    source = tmp_path / "input.jsonl"
    write(source, [("INJECTED_ANOMALY", 100, 4)], ("a", "b"))
    with (
        backend_server(tmp_path / "test.sqlite", token) as url,
        httpx.Client(base_url=url, trust_env=False) as client,
    ):

        def replay(*options):
            if stdin:
                monkeypatch.setattr("sys.stdin", StringIO(source.read_text()))
            assert (
                main(["send", str(model), "-" if stdin else str(source), "--url", url, *options])
                == 0
            )
            return client.get("/api/v1/dashboard/snapshot").raise_for_status().json()

        # B reconnects clients when a session or model version is first registered.
        assert not replay()["active_events"]
        write(source, [("INJECTED_ANOMALY", 100, 14)], ("a", "b"))
        with client.stream("GET", "/api/v1/dashboard/stream") as response:
            response.raise_for_status()
            messages = (
                json.loads(line[6:]) for line in response.iter_lines() if line.startswith("data: ")
            )
            assert next(messages)["type"] == "heartbeat"
            active = replay()
            for message in messages:
                if message["type"] in ("heartbeat", "event_upsert"):
                    break
            assert message["type"] == "event_upsert"
            assert message["payload"]["state"] == "ALERT"
        assert active["session"]["mode"] == ("LIVE" if stdin else "REPLAY")
        assert active["session"]["status"] == "RUNNING"
        assert active["model"]["version"] == "bridge-test"
        assert len(active["score_history"]) == 28
        assert len(active["active_events"]) == 1
        event = active["active_events"][0]
        assert event["event_id"] == message["payload"]["event_id"]
        assert event["state"] == "ALERT" and event["sensor_ids"] == ["a", "b"]
        assert event["evidence"][-1]["baseline"] is not None
        client.post(
            f"/api/v1/events/{event['event_id']}/review",
            json={"schema_version": "1.0", "action": "ACKNOWLEDGE", "note": None},
        ).raise_for_status()
        closed = replay("--end-session")
        assert closed["session"]["status"] == "FINISHED"
        assert len(closed["score_history"]) == 28
        assert not closed["active_events"] and len(closed["recent_events"]) == 1
        assert closed["recent_events"][0]["event_id"] == event["event_id"]
        assert closed["recent_events"][0]["review_status"] == "ACKNOWLEDGED"
