"""Build checked local JSONL, then publish it to the co-located B backend."""

import argparse
import json
from pathlib import Path

from jsonschema import Draft202012Validator

from .features import build
from .sources import CAPTURES, raw_file


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("action", choices=["build", "publish"])
    parser.add_argument("dataset", choices=sorted({c.dataset for c in CAPTURES} | {"all"}))
    parser.add_argument("--out", type=Path, required=True, help="processed files outside Git")
    parser.add_argument("--raw", type=Path, help="verified raw file cache for build")
    parser.add_argument("--fetch", action="store_true", help="download missing public files")
    parser.add_argument(
        "--schema",
        type=Path,
        default=Path("contracts/model.feature-window.schema.json"),
    )
    parser.add_argument("--port", type=int, default=8000, help="B on 127.0.0.1")
    args = parser.parse_args()
    selected = [c for c in CAPTURES if args.dataset in ("all", c.dataset)]
    if args.action == "build":
        if not args.raw:
            parser.error("build requires --raw")
        if not args.schema.is_file():
            parser.error("pass --schema /path/to/A-or-B/contracts/model.feature-window.schema.json")
        schema = json.loads(args.schema.read_text(encoding="utf-8"))
        # This is a private measurement cache. It is never an A/B feature window.
        # Use the team's feature ranges here and validate the labeled export separately.
        schema["properties"]["collection"]["required"].remove("ground_truth")
        del schema["properties"]["collection"]["properties"]["ground_truth"]
        Draft202012Validator.check_schema(schema)
        validate = Draft202012Validator(
            schema, format_checker=Draft202012Validator.FORMAT_CHECKER
        ).validate
        for capture in selected:
            path = raw_file(capture, args.raw, args.fetch)
            build(capture, path, args.out, validate)
    else:
        from .publish import publish

        publish(selected, args.out, args.port)


if __name__ == "__main__":
    main()
