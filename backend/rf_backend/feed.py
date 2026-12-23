"""`rf-model score`가 만든 JSONL을 서버로 보낸다.

python -m rf_backend.feed predictions.jsonl --interval 1
"""

from __future__ import annotations

import argparse
import json
import os
import sys
import time
import urllib.error
import urllib.request
from contextlib import nullcontext
from itertools import groupby
from typing import Any


def post(url: str, body: Any, token: str | None) -> dict[str, Any]:
    headers = {"Content-Type": "application/json"}
    if token:
        headers["Authorization"] = f"Bearer {token}"
    request = urllib.request.Request(url, json.dumps(body).encode(), headers)
    for attempt in range(6):
        try:
            with urllib.request.urlopen(request, timeout=10) as response:
                return json.load(response)
        except urllib.error.HTTPError as exc:
            if exc.code < 500 or attempt == 5:
                raise SystemExit(f"HTTP {exc.code}: {exc.read().decode(errors='replace')}") from exc
        except OSError as exc:
            if attempt == 5:
                raise SystemExit(f"서버에 연결할 수 없습니다: {exc}") from exc
        time.sleep(min(2**attempt, 10))
    raise AssertionError("unreachable")


def main() -> None:
    parser = argparse.ArgumentParser(prog="python -m rf_backend.feed")
    parser.add_argument("input", nargs="?", default="-", help="예측 JSONL 경로. -는 표준 입력")
    parser.add_argument("--url", default="http://127.0.0.1:8000")
    parser.add_argument("--interval", type=float, default=0,
                        help="서로 다른 시각의 예측 사이에 기다릴 시간(초)")
    args = parser.parse_args()
    token = os.environ.get("RF_INGEST_TOKEN")
    totals: dict[str, int] = {}
    with nullcontext(sys.stdin) if args.input == "-" else open(
        args.input, encoding="utf-8"
    ) as source:
        records = (json.loads(line) for line in source if line.strip())
        for _, group in groupby(records, key=lambda r: r.get("timestamp")):
            result = post(f"{args.url}/internal/v1/predictions", list(group), token)
            for name, count in result.items():
                totals[name] = totals.get(name, 0) + count
            if args.interval:
                time.sleep(args.interval)
    print(totals)


if __name__ == "__main__":
    main()
