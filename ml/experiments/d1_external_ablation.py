"""Check whether D1 benefits from KTH calendar features."""

from __future__ import annotations

import json
import sys
import time
from pathlib import Path

import numpy as np

ROOT = Path(__file__).resolve().parents[1]
if str(ROOT) not in sys.path:
    sys.path.insert(0, str(ROOT))

from d1_quantile_torch import prepare, train_one

OUTPUT = ROOT / "artifacts" / "d1-experiments"


def main() -> None:
    data = prepare()
    # Sequence calendar columns are in_term/exam/week_norm; target calendar
    # columns are the last three target features.
    data["sequence"][..., 10:] = 0.0
    data["target_features"][..., 9:] = 0.0
    meta = json.loads((OUTPUT / "features.json").read_text(encoding="utf-8"))
    validation_start = np.datetime64(meta["validation_start"][:10])
    test_start = np.datetime64(meta["test_start"][:10])
    dates = data["dates"]
    train_mask = dates < validation_start
    validation_mask = (dates >= validation_start) & (dates < test_start)
    refit_mask = dates < test_start
    config = {"d_model": 48, "heads": 4, "layers": 2, "dropout": 0.1,
              "lr": 1e-3, "batch": 256, "epochs": 60, "patience": 8}
    started = time.time()
    result = train_one(data, config, "ar", seed=7, train_mask=train_mask,
                       validation_mask=validation_mask, refit_mask=refit_mask,
                       save_prefix="d1_ar_no_external")
    result["seconds"] = round(time.time() - started, 1)
    (OUTPUT / "external_ablation.json").write_text(
        json.dumps(result, indent=2) + "\n", encoding="utf-8")
    print(json.dumps(result, indent=2))


if __name__ == "__main__":
    main()
