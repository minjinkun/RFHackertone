"""Train and inspect role-A model artifacts from canonical JSONL data."""

from __future__ import annotations

import argparse
import json
from collections import defaultdict
from collections.abc import Sequence
from pathlib import Path

from .dataset import load_jsonl
from .evaluation import compare_candidates
from .registry import ChannelModelRegistry
from .state_machine import AlertStateMachine


def _train(args: argparse.Namespace) -> int:
    records = load_jsonl(args.input)
    registry = ChannelModelRegistry(model_version=args.model_version).fit(
        records,
        calibration_fraction=args.calibration_fraction,
        random_state=args.random_state,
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


def _score(args: argparse.Namespace) -> int:
    registry = ChannelModelRegistry.load(args.artifact)
    records = sorted(load_jsonl(args.input), key=lambda record: record.timestamp)
    state_machines: dict[tuple[str, str], AlertStateMachine] = defaultdict(AlertStateMachine)
    output = Path(args.output) if args.output else None
    destination = output.open("w", encoding="utf-8") if output else None
    try:
        for record in records:
            explanation = registry.score(record)
            transition = state_machines[record.channel_key].update(explanation.anomaly_score)
            result = {
                "sample_id": record.sample_id,
                "timestamp": record.timestamp.isoformat(),
                "sensor_id": record.sensor_id,
                "band_name": record.band_name,
                "anomaly_score": explanation.anomaly_score,
                "state": transition.current.name,
                "state_changed": transition.changed,
                "strongest_features": explanation.strongest_features,
                "model_version": registry.model_version,
            }
            line = json.dumps(result, ensure_ascii=False)
            if destination:
                destination.write(f"{line}\n")
            else:
                print(line)
    finally:
        if destination:
            destination.close()
    return 0


def _evaluate(args: argparse.Namespace) -> int:
    report = compare_candidates(
        load_jsonl(args.input),
        candidate_names=args.candidates,
        calibration_fraction=args.calibration_fraction,
        random_state=args.random_state,
        target_false_alerts_per_hour=args.target_false_alerts_per_hour,
        stride_seconds=args.stride_seconds,
    )
    rendered = json.dumps(report.to_dict(), ensure_ascii=False, indent=2)
    if args.output:
        Path(args.output).write_text(f"{rendered}\n", encoding="utf-8")
    else:
        print(rendered)
    return 0


def build_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(prog="rf-model")
    subparsers = parser.add_subparsers(dest="command", required=True)

    train = subparsers.add_parser("train", help="train per-sensor and per-band detectors")
    train.add_argument("input", help="canonical feature JSONL")
    train.add_argument("output", help="model artifact path")
    train.add_argument("--model-version", default="rf-iforest-0.1.0")
    train.add_argument("--calibration-fraction", type=float, default=0.25)
    train.add_argument("--random-state", type=int, default=42)
    train.set_defaults(handler=_train)

    score = subparsers.add_parser("score", help="score JSONL with a fitted artifact")
    score.add_argument("artifact", help="model artifact path")
    score.add_argument("input", help="canonical feature JSONL")
    score.add_argument("--output", help="prediction JSONL; stdout when omitted")
    score.set_defaults(handler=_score)

    evaluate = subparsers.add_parser(
        "evaluate", help="compare normal-only model candidates and tune thresholds"
    )
    evaluate.add_argument("input", help="JSONL containing baseline, validation, and anomaly data")
    evaluate.add_argument("--output", help="evaluation report JSON; stdout when omitted")
    evaluate.add_argument(
        "--candidates",
        nargs="+",
        default=["robust", "isolation_forest", "ensemble", "one_class_svm", "lof"],
    )
    evaluate.add_argument("--calibration-fraction", type=float, default=0.25)
    evaluate.add_argument("--random-state", type=int, default=42)
    evaluate.add_argument("--target-false-alerts-per-hour", type=float, default=1.0)
    evaluate.add_argument("--stride-seconds", type=float, default=1.0)
    evaluate.set_defaults(handler=_evaluate)
    return parser


def main(argv: Sequence[str] | None = None) -> int:
    parser = build_parser()
    args = parser.parse_args(argv)
    return args.handler(args)


if __name__ == "__main__":
    raise SystemExit(main())
