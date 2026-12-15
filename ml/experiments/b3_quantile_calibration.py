"""Check post-hoc quantile calibration on the selected B3 transformer."""

from __future__ import annotations

import json
import sys
from pathlib import Path

import numpy as np

ROOT = Path(__file__).resolve().parents[1]
if str(ROOT) not in sys.path:
    sys.path.insert(0, str(ROOT))

from b3_quantile_torch import evaluate, prepare, run_transformer

OUTPUT = ROOT / "artifacts" / "b3-experiments"


def main() -> None:
    data, _ = prepare()
    dates = data["sequence_dates"]
    y = data["sequence_y"]
    persistence = data["sequence_persistence"]
    validation = (dates >= np.datetime64("2017-09-01")) & (dates < np.datetime64("2018-09-01"))
    test = (dates >= np.datetime64("2018-09-01")) & (dates < np.datetime64("2019-07-01"))
    config = {"d_model": 64, "heads": 4, "layers": 2, "dropout": 0.15,
              "lr": 1e-3, "batch": 64, "epochs": 120, "target": "raw"}
    result = run_transformer(data, {}, config, seed=7, return_predictions=True)
    val_y = np.asarray(result["validation_y"], dtype=np.float32)
    val_p50 = np.asarray(result["validation_p50"], dtype=np.float32)
    val_p90 = np.asarray(result["validation_p90"], dtype=np.float32)
    test_y = np.asarray(result["test_y"], dtype=np.float32)
    test_p50 = np.asarray(result["test_p50"], dtype=np.float32)
    test_p90 = np.asarray(result["test_p90"], dtype=np.float32)

    shift50 = float(np.quantile(val_y - val_p50, 0.5))
    shift90 = float(np.quantile(val_y - val_p90, 0.9))
    output = {
        "uncalibrated_validation": evaluate(
            val_y, val_p50, val_p90, persistence[validation]),
        "uncalibrated_test": evaluate(test_y, test_p50, test_p90, persistence[test]),
        "calibration_shifts": {"p50": shift50, "p90": shift90},
        "calibrated_validation": evaluate(
            val_y, val_p50 + shift50, val_p90 + shift90, persistence[validation]),
        "calibrated_test": evaluate(
            test_y, test_p50 + shift50, test_p90 + shift90, persistence[test]),
    }
    (OUTPUT / "calibration.json").write_text(
        json.dumps(output, indent=2) + "\n", encoding="utf-8")
    print(json.dumps(output, indent=2))


if __name__ == "__main__":
    main()
