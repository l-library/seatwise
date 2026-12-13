import pytest

import main


def test_unknown_task_is_rejected() -> None:
    with pytest.raises(SystemExit) as excinfo:
        main.main(["--task", "unknown"])
    assert excinfo.value.code == 2


def test_missing_source_data_fails_explicitly(tmp_path, capsys: pytest.CaptureFixture[str]) -> None:
    result = main.main(["--task", "quality", "--data-dir", str(tmp_path), "--output-dir", str(tmp_path / "out")])

    assert result == 2
    assert "HKUST daily CSV files not found" in capsys.readouterr().err
