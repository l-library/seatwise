import json
from pathlib import Path

import numpy as np
import onnxruntime as ort

ROOT = Path(__file__).resolve().parent
ARTIFACTS = ROOT / "artifacts"


def _contract():
    return json.loads((ARTIFACTS / "feature_contract.json").read_text(encoding="utf-8"))


def _session(family, contract):
    section = contract[family]
    return ort.InferenceSession(
        str(ARTIFACTS / section["mock_artifact"]), providers=["CPUExecutionProvider"]
    )


def _inputs(section, **overrides):
    values = {
        head["name"]: np.zeros((1, *head["shape"]), dtype=np.float32)
        for head in section["input_heads"]
    }
    values.update(overrides)
    return values


def test_all_six_mock_artifacts_match_declared_signatures():
    contract = _contract()
    for family in ("B1", "B2", "B3", "D1", "D2", "D3"):
        section = contract[family]
        session = _session(family, contract)
        assert [item.name for item in session.get_inputs()] == [
            head["name"] for head in section["input_heads"]
        ]
        specs = section.get("outputs") or [section["output"]]
        assert [item.name for item in session.get_outputs()] == [spec["name"] for spec in specs]
        for item, head in zip(session.get_inputs(), section["input_heads"]):
            assert item.shape[1:] == head["shape"]
        outputs = session.run(None, _inputs(section))
        for output, spec in zip(outputs, specs):
            assert output.shape[1:] == tuple(spec["shape"])


def test_b1_b2_d3_mock_values_and_formula():
    contract = _contract()
    b1 = _session("B1", contract).run(None, _inputs(contract["B1"]))
    np.testing.assert_allclose(b1[0], [[45.0, 73.5, 120.0]], rtol=0, atol=1e-4)
    np.testing.assert_allclose(b1[1], [[76.8]], rtol=0, atol=1e-4)
    b2 = _session("B2", contract).run(None, _inputs(contract["B2"]))
    np.testing.assert_allclose(b2[0], [[0.88, 0.12]], rtol=0, atol=1e-6)

    section = contract["D3"]
    inputs = _inputs(
        section,
        stay_quantiles=np.array([[45.0, 73.5, 120.0]], dtype=np.float32),
        mean_stay_minutes=np.array([[76.8]], dtype=np.float32),
        no_show_probabilities=np.array([[0.88, 0.12]], dtype=np.float32),
        seat_context=np.array([[100.0, 20.0, 30.0]], dtype=np.float32),
    )
    waste = _session("D3", contract).run(None, inputs)[0]
    np.testing.assert_allclose(waste, [[72.0]], rtol=0, atol=1e-3)


def test_mock_batch_dimension_is_dynamic():
    contract = _contract()
    for family in ("B1", "B2", "B3", "D1", "D2", "D3"):
        section = contract[family]
        inputs = {
            head["name"]: np.zeros((2, *head["shape"]), dtype=np.float32)
            for head in section["input_heads"]
        }
        outputs = _session(family, contract).run(None, inputs)
        for output, spec in zip(outputs, section.get("outputs") or [section["output"]]):
            assert output.shape[0] == 2
            assert output.shape[1:] == tuple(spec["shape"])
