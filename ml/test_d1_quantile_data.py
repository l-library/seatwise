import json
import shutil
from pathlib import Path

import numpy as np
import pandas as pd

from experiments import d1_quantile_data

ROOT = Path(__file__).resolve().parent


def test_build_uses_full_timestamps_and_training_only_capacity(tmp_path):
    data_dir = tmp_path / "data"
    output_dir = tmp_path / "d1"
    kth_dir = data_dir / "kth"
    kth_dir.mkdir(parents=True)
    times = pd.date_range("2025-01-01", periods=12 * 48, freq="30min")
    values = np.full(len(times), 10.0, dtype="float64")
    values[times >= pd.Timestamp("2025-01-09")] = 90.0
    pd.DataFrame({"time": times, "Zone A": values}).to_parquet(
        kth_dir / "train-00000-of-00001.parquet", index=False)
    shutil.copytree(ROOT / "data" / "external", data_dir / "external")

    d1_quantile_data.build(data_dir, output_dir)

    data = np.load(output_dir / "data.npz")
    meta = json.loads((output_dir / "features.json").read_text(encoding="utf-8"))
    assert data["dates"].dtype == np.dtype("datetime64[ns]")
    assert " " in meta["validation_start"]
    assert meta["zones"] == ["Zone A"]
    zone_features = data["zone_features"]
    assert zone_features[0, -1] == 10.0

    validation_start = np.datetime64(meta["validation_start"])
    test_start = np.datetime64(meta["test_start"])
    dates = data["dates"]
    label_end = data["label_end"]
    train = label_end < validation_start
    validation = (dates >= validation_start) & (label_end < test_start)
    assert train.any() and validation.any() and (dates >= test_start).any()
    assert np.all(label_end[train] < validation_start)
    assert np.all(label_end[validation] < test_start)
    assert np.all(dates[validation] >= validation_start)
