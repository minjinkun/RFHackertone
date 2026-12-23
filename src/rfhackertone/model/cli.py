"""Train and inspect role-A model artifacts from canonical JSONL data."""

from __future__ import annotations

import argparse
import json
import os
import sys
from collections.abc import Sequence
from contextlib import nullcontext
from dataclasses import asdict
from pathlib import Path

import httpx

from .candidates import AVAILABLE_CANDIDATES, CANDIDATE_NAMES
from .dataset import load_jsonl, read_jsonl
from .delivery import live_frames, send_frames
from .evaluation import assess, compare_candidates
from .events import DashboardEvents
from .pipeline import frames
from .registry import BASELINES, ChannelModelRegistry


def _train(args: argparse.Namespace) -> int:
    records = load_jsonl(args.input)
    registry = ChannelModelRegistry(
        model_version=args.model_version or f"rf-{args.candidate}-{args.baseline}-0.2.0",
        candidate=args.candidate,
        baseline=args.baseline,
    ).fit(
        records,
        calibration_fraction=args.calibration_fraction,
        random_state=args.random_state,
        stride_seconds=args.stride_seconds,
    )
    registry.save(args.output)
    for key in registry.channel_keys:
        summary = registry.training_summary[key]
        print(
            f"trained {key[0]}/{key[1]}: "
            f"{summary.training_windows} train, {summary.calibration_windows} calibration"
        )
    print(f"saved {args.output}")
    return 0


def _output(path):
    if not path:
        return nullcontext(sys.stdout)
    target = Path(path)
    target.parent.mkdir(parents=True, exist_ok=True)
    return target.open("w", encoding="utf-8")


def _score(args: argparse.Namespace) -> int:
    registry = ChannelModelRegistry.load(args.artifact)
    scored = registry.score_batch(load_jsonl(args.input))
    explanations = {w.sample_id: exp for w, exp in scored}
    adapter = DashboardEvents(registry.model_version)
    with _output(args.output) as destination:

        def emit(item):
            print(json.dumps(item, ensure_ascii=False, allow_nan=False), file=destination)

        for frame in frames((w for w, _ in scored), registry.policy):
            if args.command == "events":
                for message in adapter.apply(frame):
                    emit(message)
                continue
            for w, transition in frame.updates:
                emit(
                    {
                        "sample_id": w.sample_id,
                        "timestamp": w.timestamp.isoformat(),
                        "session_id": w.session_id,
                        "sensor_id": w.sensor_id,
                        "band_name": w.band_name,
                        "anomaly_score": w.score,
                        "state": transition.current.name,
                        "state_changed": transition.changed,
                        "fused_state": frame.fused.state.name,
                        "strongest_features": explanations[w.sample_id].strongest_features,
                        "model_version": registry.model_version,
                    }
                )
        if args.command == "events" and args.end_session:
            for session in sorted({w.session_id for w, _ in scored}):
                for message in adapter.finish(session):
                    emit(message)
    return 0


def _send(args: argparse.Namespace) -> int:
    registry = ChannelModelRegistry.load(args.artifact)
    if args.input == "-":
        stream = live_frames(registry, read_jsonl(sys.stdin, ordered=True))
    else:
        rows = load_jsonl(args.input)
        if len({row.session_id for row in rows}) > 1:
            raise ValueError("send requires one session")
        stream = frames((w for w, _ in registry.score_batch(rows)), registry.policy)
    token = os.environ.get("RF_INGEST_TOKEN")
    headers = {"Authorization": f"Bearer {token}"} if token else {}
    try:
        url = httpx.URL(args.url)
    except httpx.InvalidURL as exc:
        raise ValueError("invalid backend URL") from exc
    if (
        url.scheme not in ("http", "https")
        or not url.host
        or url.userinfo
        or url.query
        or url.fragment
    ):
        raise ValueError("use an HTTP(S) backend URL without credentials, query or fragment")
    with httpx.Client(base_url=url, headers=headers, timeout=10, trust_env=False) as client:
        result = send_frames(
            client,
            stream,
            registry.model_version,
            mode=args.mode or ("LIVE" if args.input == "-" else "REPLAY"),
            interval=args.interval,
            end_session=args.end_session,
        )
    print(json.dumps(result, ensure_ascii=False))
    return 0


def _assess(args: argparse.Namespace) -> int:
    registry = ChannelModelRegistry.load(args.artifact)
    metrics = assess(registry, load_jsonl(args.input))
    with _output(args.output) as destination:
        print(
            json.dumps(
                {
                    "model_version": registry.model_version,
                    "policy": asdict(registry.policy),
                    **asdict(metrics),
                },
                ensure_ascii=False,
                indent=2,
                allow_nan=False,
            ),
            file=destination,
        )
    return 0


def _evaluate(args: argparse.Namespace) -> int:
    report = compare_candidates(
        load_jsonl(args.input),
        candidate_names=args.candidates,
        baselines=args.baselines,
        save_best=args.save_best,
        calibration_fraction=args.calibration_fraction,
        random_state=args.random_state,
        target_false_alerts_per_hour=args.target_false_alerts_per_hour,
        stride_seconds=args.stride_seconds,
    )
    rendered = json.dumps(report.to_dict(), ensure_ascii=False, indent=2)
    with _output(args.output) as destination:
        print(rendered, file=destination)
    if args.save_best and not report.recommended_candidate:
        print("No eligible model. No artifact written.", file=sys.stderr)
        return 2
    return 0


def _benchmark(args: argparse.Namespace) -> int:
    from .benchmark import benchmark
    from .report import write_report

    if args.demo:
        if args.input or args.test or args.source not in (None, "synthetic"):
            raise ValueError("--demo uses built-in synthetic samples only")
        if args.stride_seconds != 1:
            raise ValueError("--demo uses a one-second stride")
        from .demo import demo_data

        development, test = demo_data()
        source = "synthetic"
    else:
        if not args.input or not args.test:
            raise ValueError("provide development and test JSONL files, or use --demo")
        development, test = load_jsonl(args.input), load_jsonl(args.test)
        source = args.source or "unknown"
    report = benchmark(
        development,
        test,
        source=source,
        baseline=args.baseline,
        target_per_hour=args.target_false_alerts_per_hour,
        stride_seconds=args.stride_seconds,
        require_multiple=args.require_multiple,
    )
    output_dir = Path(args.output_dir or ("artifacts/demo" if args.demo else "artifacts/benchmark"))
    write_report(report, output_dir, inputs=[Path(p) for p in (args.input, args.test) if p])
    print(f"{source} | {output_dir}/comparison.svg | {output_dir}/scenarios.svg")
    for r in report.results:
        print(
            f"{r.name:18} recall={r.test.event_recall:.1%}  false alerts/h={r.test.normal.false_alerts_per_hour:.2f}"
            + ("  [development pick]" if r.representative else "")
            + ("" if r.test_target_met else "  [over target]")
        )
    if report.recall_delta_pp is None:
        print("Comparison withheld: both development picks must meet the test false-alert target.")
    else:
        print(
            f"Recall difference (ML minus rules): {report.recall_delta_pp:+.1f} percentage points"
        )
    return 0


def build_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(prog="rf-model")
    subparsers = parser.add_subparsers(dest="command", required=True)

    train = subparsers.add_parser("train", help="train per-sensor and per-band detectors")
    train.add_argument("input", help="canonical feature JSONL")
    train.add_argument("output", help="model artifact path")
    train.add_argument("--model-version")
    train.add_argument("--stride-seconds", type=float, default=1.0)
    train.add_argument("--candidate", choices=AVAILABLE_CANDIDATES, default="ensemble")
    train.add_argument("--baseline", choices=BASELINES, default="pooled")
    train.add_argument("--calibration-fraction", type=float, default=0.25)
    train.add_argument("--random-state", type=int, default=42)
    train.set_defaults(handler=_train)

    for name, help_text in (
        ("score", "score each window"),
        ("events", "emit dashboard stream JSONL"),
        ("assess", "evaluate frozen policy on later test sessions"),
    ):
        command = subparsers.add_parser(name, help=help_text)
        command.add_argument("artifact", help="trusted model artifact")
        command.add_argument("input", help="feature JSONL")
        command.add_argument("--output", help="default: stdout")
        if name == "events":
            command.add_argument(
                "--end-session", action="store_true", help="resolve active events at end of replay"
            )
        command.set_defaults(handler=_assess if name == "assess" else _score)

    send = subparsers.add_parser("send", help="score one session and send fused events to B")
    send.add_argument("artifact", help="trusted model artifact")
    send.add_argument("input", help="feature JSONL file or - for ordered stdin")
    send.add_argument("--url", default="http://127.0.0.1:8000", help="B backend base URL")
    send.add_argument(
        "--mode", choices=("LIVE", "REPLAY"), help="default LIVE for stdin, REPLAY for files"
    )
    send.add_argument("--interval", type=float, default=0, help="seconds between timestamps")
    send.add_argument(
        "--end-session", action="store_true", help="close events and mark session FINISHED at EOF"
    )
    send.set_defaults(handler=_send, output=None)

    evaluate = subparsers.add_parser(
        "evaluate", help="compare normal-only model candidates and tune thresholds"
    )
    evaluate.add_argument("input", help="JSONL containing baseline, validation, and anomaly data")
    evaluate.add_argument("--output", help="evaluation report JSON; stdout when omitted")
    evaluate.add_argument(
        "--candidates",
        nargs="+",
        choices=AVAILABLE_CANDIDATES,
        default=CANDIDATE_NAMES,
    )
    evaluate.add_argument("--baselines", nargs="+", choices=BASELINES, default=["pooled"])
    evaluate.add_argument("--save-best", help="save the fitted winner and policy together")
    evaluate.add_argument("--calibration-fraction", type=float, default=0.25)
    evaluate.add_argument("--random-state", type=int, default=42)
    evaluate.add_argument("--target-false-alerts-per-hour", type=float, default=1.0)
    evaluate.add_argument("--stride-seconds", type=float, default=1.0)
    evaluate.set_defaults(handler=_evaluate)

    bench = subparsers.add_parser("benchmark", help="compare rules and ML on later test sessions")
    bench.add_argument("input", nargs="?", help="development JSONL")
    bench.add_argument("test", nargs="?", help="later test JSONL")
    bench.add_argument(
        "--source", choices=("synthetic", "real", "unknown"), help="label data origin in reports"
    )
    bench.add_argument("--demo", action="store_true", help="run the built-in synthetic example")
    bench.add_argument("--output-dir")
    bench.add_argument("--baseline", choices=BASELINES, default="pooled")
    bench.add_argument("--target-false-alerts-per-hour", type=float, default=1.0)
    bench.add_argument("--stride-seconds", type=float, default=1.0)
    bench.add_argument(
        "--require-multiple", action="store_true", help="require two sensors for all methods"
    )
    bench.set_defaults(handler=_benchmark, output=None)
    return parser


def main(argv: Sequence[str] | None = None) -> int:
    parser = build_parser()
    args = parser.parse_args(argv)
    paths = [
        Path(p).resolve()
        for p in (
            args.input,
            args.output,
            getattr(args, "artifact", None),
            getattr(args, "save_best", None),
            getattr(args, "test", None),
        )
        if p
    ]
    if len(paths) != len(set(paths)):
        parser.error("input, artifact and report paths must be distinct")
    try:
        return args.handler(args)
    except (ValueError, OSError) as exc:
        parser.error(str(exc))


if __name__ == "__main__":
    raise SystemExit(main())
