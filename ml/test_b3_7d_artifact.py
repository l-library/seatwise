from pathlib import Path

import numpy as np
import onnxruntime as ort

from final_pipeline import current_release

ROOT = Path(__file__).resolve().parent
ARTIFACTS = ROOT / "artifacts"


def test_b3_7d_artifact_contract_and_rollout():
    release = current_release(ARTIFACTS) or ARTIFACTS
    path = release / "b3-demand-7d-2026w51.onnx"
    session = ort.InferenceSession(str(path), providers=["CPUExecutionProvider"])
    inputs = {item.name: item for item in session.get_inputs()}
    assert inputs["sequence"].shape == ["batch", 28, 13]
    assert inputs["target_features"].shape == ["batch", 7, 14]
    assert session.get_outputs()[0].shape == ["batch", 7, 2]

    sequence = np.zeros((1, 28, 13), dtype=np.float32)
    sequence[:, :, 0] = np.log1p(3000.0)
    target = np.zeros((1, 7, 14), dtype=np.float32)
    target[:, :, 7] = 1.0
    timetable = np.zeros((1, 7), dtype=np.float32)
    holiday = np.zeros((1, 2), dtype=np.float32)
    output = session.run(None, {
        "sequence": sequence,
        "target_features": target,
        "timetable_context": timetable,
        "holiday_context": holiday,
    })[0]
    assert output.shape == (1, 7, 2)
    assert np.isfinite(output).all()
    assert (output[0, :, 1] >= output[0, :, 0]).all()
    assert (output > 0).all()
