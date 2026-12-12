"""Minimal runnable checks for the week-3 pipeline."""

import json

import numpy as np
import onnxruntime as ort
import pytest

from seatwise import config, quality

requires_data = pytest.mark.skipif(
    not (config.HKUST_DIR.exists() and config.KTH_FILE.exists()),
    reason="raw datasets live under ml/data and are not committed",
)


@requires_data
def test_quality_covers_six_dimensions_for_both_datasets():
    report = quality.run()
    assert len(report["records"]) == 12
    for dataset in ("HKUST", "KTH"):
        dimensions = {record["dimension"] for record in report["records"]
                      if record["dataset"] == dataset}
        assert dimensions == set(quality.DIMENSIONS)


def test_onnx_matches_exported_expectations():
    fixture = json.loads((config.MODEL_DIR / "parity.json").read_text(encoding="utf-8"))
    session = ort.InferenceSession(str(config.MODEL_DIR / fixture["model"]),
                                   providers=["CPUExecutionProvider"])
    raw = np.array(fixture["features"], dtype=np.float32)
    standardized = (raw - np.array(fixture["mean"], dtype=np.float32)) / np.array(
        fixture["std"], dtype=np.float32)
    actual = session.run(None, {"features": standardized})[0].ravel()
    expected = np.array(fixture["expected"])
    assert float(np.max(np.abs(actual - expected))) < 1e-6
