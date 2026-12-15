from pathlib import Path

import final_pipeline


def test_passing_gates_publish_the_release_set(tmp_path, monkeypatch):
    output = tmp_path / "artifacts"
    output.mkdir()
    (output / "b3-demand-2026w51.onnx").write_bytes(b"old-artifact")

    monkeypatch.setattr(final_pipeline, "run_quality",
                        lambda data_dir, output_dir: {"passed": 6, "total": 6})
    monkeypatch.setattr(final_pipeline, "_report", lambda data_dir, work_dir: {
        "evaluated_models": 3,
        "passed_models": 3,
        "candidate_artifacts": 6,
    })

    def stage(data_dir, work_dir):
        for name in final_pipeline.ARTIFACT_FILES:
            if name != "feature_contract.json":
                (work_dir / name).write_bytes(new_bytes(name))

    monkeypatch.setattr(final_pipeline, "_train", stage)

    result = final_pipeline.run_final_backtest(tmp_path / "data", output, export=True)

    assert result["candidate_artifacts"] == 6
    for name in final_pipeline.ARTIFACT_FILES:
        if name != "feature_contract.json":
            assert (output / name).read_bytes() == new_bytes(name)
    assert (output / "feature_contract.json").is_file()
    assert (output / "backtest.json").is_file()


def new_bytes(name):
    return f"new-{name}".encode()


def test_failed_gates_leave_published_artifacts_untouched(tmp_path, monkeypatch):
    output = tmp_path / "artifacts"
    output.mkdir()
    sentinel = output / "b3-demand-2026w51.onnx"
    sentinel.write_bytes(b"old-artifact")

    monkeypatch.setattr(final_pipeline, "run_quality",
                        lambda data_dir, output_dir: {"passed": 6, "total": 6})
    monkeypatch.setattr(final_pipeline, "_train",
                        lambda data_dir, work_dir: (work_dir / "staged").mkdir())
    monkeypatch.setattr(final_pipeline, "_report", lambda data_dir, work_dir: {
        "evaluated_models": 3,
        "passed_models": 0,
        "candidate_artifacts": 6,
    })

    result = final_pipeline.run_final_backtest(tmp_path / "data", output, export=True)

    assert result["candidate_artifacts"] == 0
    assert sentinel.read_bytes() == b"old-artifact"
    assert not (output / "backtest.json").exists()
