import pytest

import main
from seatwise import config

requires_data = pytest.mark.skipif(
    not (config.HKUST_DIR.exists() and config.KTH_FILE.exists()),
    reason="raw datasets live under ml/data and are not committed",
)


@requires_data
@pytest.mark.parametrize("task", sorted(main.TASKS))
def test_task_prints_and_returns_zero(task: str, capsys: pytest.CaptureFixture[str]) -> None:
    assert main.main(["--task", task]) == 0
    assert task in capsys.readouterr().out


def test_unknown_task_is_rejected() -> None:
    with pytest.raises(SystemExit) as excinfo:
        main.main(["--task", "unknown"])
    assert excinfo.value.code == 2
