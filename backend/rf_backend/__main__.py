from __future__ import annotations

import argparse
from contextlib import suppress

from .app import Server, create_app
from .config import Settings


def main() -> None:
    parser = argparse.ArgumentParser(prog="python -m rf_backend")
    parser.add_argument("--demo", action="store_true", help="모델 없이 계약 예시를 재생한다")
    parser.add_argument("--host", default="127.0.0.1")
    parser.add_argument("--port", type=int, default=8000)
    args = parser.parse_args()
    app = create_app(Settings.from_env(demo=args.demo))
    with suppress(KeyboardInterrupt):
        Server(app, host=args.host, port=args.port).run()


if __name__ == "__main__":
    main()
