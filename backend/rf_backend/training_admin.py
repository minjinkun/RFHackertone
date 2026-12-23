"""학습용 DB 관리 명령. 운영 DB는 열지 않는다.

python -m rf_backend.training_admin init | check | backup | restore | reset | import | export
"""

from __future__ import annotations

import argparse
import json
import os
import sqlite3
import time
from itertools import islice
from pathlib import Path

from .config import Settings
from .contract import ApiError, bad_request, parse_json
from .training import (
    MAX_BATCH,
    Exporter,
    TrainingStore,
    backup,
    open_db,
    restore,
    set_aside,
    verify,
)


def _parse(line: str, number: int):
    try:
        return parse_json(line.encode())
    except ApiError:
        return bad_request(f"line {number} is not valid JSON")


def _import(path: str, source: str) -> int:
    store, totals, failed = TrainingStore(path), {}, 0
    with open(source, encoding="utf-8") as lines:
        numbered = ((n, line) for n, line in enumerate(lines, 1) if line.strip())
        while chunk := list(islice(numbered, MAX_BATCH)):
            result = store.ingest([_parse(line, n) for n, line in chunk])
            for error in result.pop("errors"):
                failed += 1
                if failed <= 20:
                    print(f"{source}:{chunk[error['index']][0]}: {error['message']}")
            for name, count in result.items():
                totals[name] = totals.get(name, 0) + count
    store.close()
    print(json.dumps(totals))
    return 1 if failed else 0


def _export(path: str, name: str, version: int, output: str) -> int:
    verify(path)
    store = TrainingStore(path)
    dataset = store.dataset(name, version)
    exporter, partial = Exporter(dataset), f"{output}.partial"
    with open(partial, "wb") as target:
        while data := exporter.next(store):
            target.write(data)
    os.replace(partial, output)
    store.close()
    print(f"{output}: {dataset['sample_count']} samples, sha256 {dataset['sha256']}")
    return 0


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(prog="python -m rf_backend.training_admin")
    commands = parser.add_subparsers(dest="command", required=True)
    commands.add_parser("init", help="DB가 없으면 만든다")
    commands.add_parser("check", help="무결성을 검사한다")
    item = commands.add_parser("backup", help="일관된 사본을 만든다. 서버 실행 중에도 가능하다")
    item.add_argument("file", nargs="?")
    item = commands.add_parser("restore", help="백업으로 교체한다. 기존 DB는 보관한다")
    item.add_argument("file")
    commands.add_parser("reset", help="기존 DB를 보관하고 빈 DB를 만든다")
    item = commands.add_parser("import", help="특징 JSONL을 저장한다")
    item.add_argument("file")
    item = commands.add_parser("export", help="데이터셋을 JSONL로 저장한다")
    item.add_argument("name")
    item.add_argument("version", type=int)
    item.add_argument("file")
    args = parser.parse_args(argv)
    path = Settings.from_env().training_db_path
    try:
        if args.command == "init":
            open_db(path).close()
            print(f"ready: {path}")
        elif args.command == "check":
            verify(path)
            print(f"ok: {path}")
        elif args.command == "backup":
            name = f"rf_training-{time.strftime('%Y%m%d-%H%M%S')}.sqlite3"
            print(backup(path, args.file or str(Path(path).parent / "backups" / name)))
        elif args.command in ("restore", "reset"):
            if args.command == "restore":
                kept = restore(path, args.file)
            else:
                kept = set_aside(path, "before-reset")
                open_db(path).close()
            print(f"ready: {path}" + (f"\nprevious: {kept}" if kept else ""))
        elif args.command == "import":
            return _import(path, args.file)
        else:
            return _export(path, args.name, args.version, args.file)
    except (sqlite3.Error, OSError, ValueError, ApiError) as exc:
        raise SystemExit(f"error: {exc}") from exc
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
