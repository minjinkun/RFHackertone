import json
import subprocess
import sys
from contextlib import nullcontext
from io import BytesIO
from threading import Event
from zipfile import ZipFile

import pytest

from location import experiment
from model.hackrf_spectrum.collector import measure_hackrf as v2


def test_shell_preview_from_outside_repo_uses_no_hardware(tmp_path):
    launcher = experiment.ROOT / "location/room_test.sh"
    result = subprocess.run(
        ["sh", str(launcher)], cwd=tmp_path, capture_output=True, text=True, check=True
    )
    assert result.stdout.count("(INSIDE)") == result.stdout.count("(OUTSIDE)") == 2
    assert not list(tmp_path.iterdir())


def test_stream_reads_only_complete_rows_and_drains_on_exit(tmp_path):
    session = tmp_path / "hackrf_id_room_door-in_2.4g_active_hotspot"
    session.mkdir()
    file = session / "spectrum.jsonl"
    file.write_bytes(b'{"window_id":0}\n{"window_id":')
    finished = Event()
    rows = experiment.incoming(tmp_path, "room_door-in", finished)
    assert next(rows) == {"window_id": 0}
    with file.open("ab") as stream:
        stream.write(b'1}\n{"window_id":2}\n{"window_id":')
    finished.set()
    assert list(rows) == [{"window_id": 1}, {"window_id": 2}]


def test_original_collector_with_simulated_radio(tmp_path, monkeypatch, capsys):
    # Exercise the real CLI, prompts, archive writer and scoring without opening a radio.
    sweep = tmp_path / "hackrf_sweep"
    sweep.touch(mode=0o755)
    monkeypatch.setenv("PATH", str(tmp_path))
    prompts = []
    monkeypatch.setattr("builtins.input", lambda text: prompts.append(text))
    monkeypatch.setattr(v2, "run_sweep_batch", lambda *_: None)
    monkeypatch.setattr(v2, "SweepStream", lambda *_: nullcontext())

    def run(command, cwd, check):
        assert (
            check
            and (cwd / command[2]).read_bytes() == (experiment.COLLECTOR / command[2]).read_bytes()
        )
        assert (cwd / "bin/hackrf_sweep.exe").resolve() == sweep
        monkeypatch.setattr(v2, "ROOT", cwd)
        monkeypatch.setattr(v2, "SWEEP", cwd / "bin/hackrf_sweep.exe")
        monkeypatch.setattr(sys, "argv", command[2:])
        windows = iter(range(18))

        def acquire(preset, *args, **kwargs):
            index = next(windows)
            bins = [[-60.0 + (index % 4) / 100] for _ in range(84)]
            if index >= 12 and not command[command.index("--zone") + 1].endswith("wall-in"):
                bins[27:48] = [[-45.0]] * 21
            return v2.summarize_bins(bins, preset, 1)

        monkeypatch.setattr(v2, "acquire_window", acquire)
        v2.main()

    monkeypatch.setattr(subprocess, "run", run)
    folder = tmp_path / "room-test"
    experiment.collect(folder)
    assert len(prompts) == 8
    assert capsys.readouterr().out.count("[경고]") == 15
    paths = list(folder.glob("*.zip"))
    assert len(paths) == 4
    for path in paths:
        with ZipFile(path) as archive:
            meta = json.loads(archive.read("manifest.json"))
        assert meta["requested_seconds"] == {"HOTSPOT_OFF": 120, "HOTSPOT_ON": 60}
        assert meta["spectrum"]["lna_db"] == meta["spectrum"]["vga_db"] == 24
        assert not meta["spectrum"]["amp_enabled"]
    results = experiment.score(folder)
    assert [r["target"] for r in results] == ["INSIDE", "OUTSIDE", "OUTSIDE", "INSIDE"]
    assert [r["inside"] for r in results] == [5, 5, 5, 0]
    assert [r["no_alert"] for r in results] == [1, 1, 1, 6]
    assert all(r["outside"] == r["off_alerts"] == 0 for r in results)
    bundle = tmp_path / "manual.zip"
    with ZipFile(bundle, "w") as outer:
        for manual, key in experiment.MANUAL_ZONES.items():
            nested = BytesIO()
            path = next(p for p in paths if f"room-test_{key}_" in p.name)
            with ZipFile(path) as archive, ZipFile(nested, "w") as renamed:
                for name in archive.namelist():
                    data = archive.read(name).replace(f"room-test_{key}".encode(), manual.encode())
                    renamed.writestr(name, data)
            outer.writestr(f"measurements/{manual}.zip", nested.getvalue())
    assert experiment.score(bundle) == results
    assert not (tmp_path / "measurements").exists()
    partial = paths[0].rename(folder / "broken.partial.zip")
    with pytest.raises(ValueError):
        experiment.score(folder)
    partial.rename(paths[0])
    (folder / "duplicate.zip").write_bytes(paths[0].read_bytes())
    with pytest.raises(ValueError):
        experiment.score(folder)
    (folder / "duplicate.zip").unlink()
    with ZipFile(paths[0]) as archive:
        replacement = {name: archive.read(name) for name in archive.namelist()}
    paths[0].unlink()
    with pytest.raises(ValueError):
        experiment.score(folder)
    with ZipFile(paths[0], "w") as archive:
        for name, data in replacement.items():
            archive.writestr(name, data.replace(b"room-test_", b"another-run_"))
    with pytest.raises(ValueError):
        experiment.score(folder)
