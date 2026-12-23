"""Paired, normal-only training on C's measured v1/v2 splits using A's CLI."""

import argparse
import json
from pathlib import Path
from zipfile import ZipFile

from ..public_rf.sources import digest
from .check_scores import check

CANDIDATES = (
    "persistence",
    "lstm",
    "robust",
    "ensemble",
    "isolation_forest",
    "one_class_svm",
    "lof",
)


def retrain(out):
    from rfhackertone.model.cli import main
    from rfhackertone.model.logatec import calibrate, replay

    def run(*args):
        if main(list(map(str, args))) != 0:
            raise RuntimeError(f"Model command failed: {args[0]}")

    out.mkdir(parents=True, exist_ok=False)
    folders = [out / version for version in ("v1", "v2")]
    for folder in folders:
        with ZipFile(Path(__file__).with_name(f"logatec-{folder.name}.zip")) as archive:
            archive.extractall(folder)
    old, new = folders
    if digest(old / "labels.csv") != digest(new / "labels.csv"):
        raise ValueError("Cannot compare different labels")

    # Only development files reach model fitting, calibration and selection.
    for folder in folders:
        run(
            "train",
            folder / "dev.jsonl",
            out / f"lstm-{folder.name}.joblib",
            "--candidate",
            "lstm",
            "--model-version",
            f"rf-lstm-{folder.name}",
        )
    best = out / "selected.joblib"
    run(
        "evaluate",
        new / "dev.jsonl",
        "--candidates",
        *CANDIDATES,
        "--output",
        out / "development.json",
        "--save-best",
        best,
    )
    development = json.loads((out / "development.json").read_text())
    report = {
        "candidate": development["recommended_candidate"],
        "policy": development["recommended_policy"],
        "credit": json.loads((new / "manifest.json").read_text())["credit"],
        "models": {},
    }
    for key, folder in [("lstm-v1", old), ("lstm-v2", new), ("selected", new)]:
        model = out / f"{key}.joblib"
        cut = calibrate(model, folder / "validation-context.jsonl")
        result = {"decision_cut": cut}
        for split in ("validation", "test"):
            scores = out / f"{key}-{split}.jsonl"
            source = folder / f"{split}-context.jsonl"
            replay(model, source, scores, cut)
            result[split] = check(folder, split, scores)
        assess = out / f"{key}-assess.json"
        run("assess", model, folder / "test.jsonl", "--output", assess)
        isolated = json.loads(assess.read_text())
        result["isolated_test"] = {
            "detected": sum(e["delay_seconds"] is not None for e in isolated["episodes"]),
            "episodes": len(isolated["episodes"]),
            "normal_alerts": isolated["normal"]["alert_entries"],
        }
        report["models"][key] = result
        print(key, result["test"]["window_roc_auc"], result["isolated_test"])
    (out / "comparison.json").write_text(
        json.dumps(report, indent=2, ensure_ascii=False) + "\n", encoding="utf-8"
    )


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--out", type=Path, required=True, help="new experiment directory")
    retrain(parser.parse_args().out)
