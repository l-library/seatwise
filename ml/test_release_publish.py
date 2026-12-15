import subprocess
import sys
from pathlib import Path

import final_pipeline

ROOT = Path(__file__).resolve().parent


def test_killed_publish_keeps_old_pointer_and_release(tmp_path):
    output = tmp_path / "artifacts"
    old_release = output / "releases" / "old"
    old_release.mkdir(parents=True)
    (old_release / "b3-demand-2026w51.onnx").write_bytes(b"old-b3")
    pointer = output / "CURRENT_RELEASE"
    pointer.write_text("releases/old", encoding="utf-8")

    staged = tmp_path / "staged"
    staged.mkdir()
    names = tuple(final_pipeline.ARTIFACT_FILES) + ("backtest.json",)
    for name in names:
        (staged / name).write_bytes(f"new-{name}".encode())

    child = r"""
import sys, time
from pathlib import Path
import final_pipeline as fp

original = fp.shutil.copy2
calls = 0

def copy2(source, destination):
    global calls
    original(source, destination)
    calls += 1
    if calls == 3:
        print("READY", flush=True)
        time.sleep(60)

fp.shutil.copy2 = copy2
fp._publish(Path(sys.argv[1]), Path(sys.argv[2]), tuple(sys.argv[3:]))
"""
    process = subprocess.Popen(
        [sys.executable, "-c", child, str(staged), str(output), *names],
        cwd=ROOT, stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=True)
    try:
        assert process.stdout.readline().strip() == "READY"
        process.kill()
        process.wait(timeout=30)
    finally:
        if process.poll() is None:
            process.kill()
            process.wait(timeout=30)

    assert process.returncode != 0
    assert pointer.read_text(encoding="utf-8") == "releases/old"
    assert final_pipeline.current_release(output) == old_release.resolve()
    assert (old_release / "b3-demand-2026w51.onnx").read_bytes() == b"old-b3"
