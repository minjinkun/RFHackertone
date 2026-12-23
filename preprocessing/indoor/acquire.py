"""Fetch only the public measurements referenced by this build."""

import hashlib
import json
import shutil
import time
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path
from urllib.request import Request, urlopen


def open_source(url):
    headers = {
        "User-Agent": "RFHackertone/1.0 (academic dataset downloader; https://github.com/minjinkun/RFHackertone)"
    }
    return urlopen(Request(url, headers=headers), timeout=180)


def digest(path):
    with path.open("rb") as stream:
        return hashlib.file_digest(stream, "sha256").hexdigest()


def verify(root, download=False, *, manifest=None):
    if manifest is None:
        manifest = json.loads(Path(__file__).with_name("sources.json").read_text())

    def fetch(name):
        file = root / name
        meta = manifest[name]
        if not file.exists() and download:
            file.parent.mkdir(parents=True, exist_ok=True)
            temp = file.with_suffix(file.suffix + ".part")
            for attempt in range(3):
                try:
                    with (
                        open_source(meta["url"]) as source,
                        temp.open("wb") as dest,
                    ):
                        shutil.copyfileobj(source, dest)
                    if digest(temp) != meta["sha256"]:
                        raise OSError("unexpected download content")
                    temp.replace(file)
                    break
                except OSError:
                    temp.unlink(missing_ok=True)
                    if attempt == 2:
                        raise
                    time.sleep(2**attempt)
        if not file.is_file() or digest(file) != meta["sha256"]:
            raise ValueError(f"Missing or changed source file {name}")

    with ThreadPoolExecutor(3) as pool:
        list(pool.map(fetch, manifest))
    return len(manifest)
