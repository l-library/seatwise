"""Train B3 (daily demand) and D2 (find-seat availability) and export ONNX artifacts."""

import json
import math
from dataclasses import dataclass

import numpy as np
import onnx
from onnx import TensorProto, helper, numpy_helper
import onnxruntime as ort

from . import config, data


@dataclass
class B3Model:
    weights: np.ndarray
    feature_names: list[str]


@dataclass
class D2Model:
    mean: np.ndarray
    std: np.ndarray
    weights: np.ndarray
    bias: float
    feature_names: list[str]


def train_b3() -> B3Model:
    built = data.build_b3_frame()
    fit = built.frame[built.frame.index <= config.B3_FIT_END]
    means = fit.groupby("dow")["y"].mean().reindex(range(7)).to_numpy(dtype=float)
    shape = means / means.mean()
    return B3Model(weights=shape, feature_names=built.feature_names)


def _standardize(train: np.ndarray) -> tuple[np.ndarray, np.ndarray]:
    mean = train.mean(axis=0)
    std = train.std(axis=0) + 1e-9
    return mean, std


def split_index(size: int) -> tuple[int, int]:
    train = int(size * config.D2_TRAIN_RATIO)
    valid = int(size * config.D2_VALID_RATIO)
    return train, valid


def train_d2() -> tuple[D2Model, data.D2Dataset, tuple[int, int]]:
    dataset = data.build_d2_dataset()
    train, valid = split_index(len(dataset.features))
    mean, std = _standardize(dataset.features[:train])
    standardized = (dataset.features - mean) / std
    # Availability = 1 - utilisation; ridge (small L2) keeps the linear scorer stable
    # when a zone has a constant offset. The validation slice guards the split.
    target = 1.0 - dataset.util_target
    gram = standardized[:train].T @ standardized[:train] + 1e-3 * np.eye(standardized.shape[1])
    weights = np.linalg.solve(gram, standardized[:train].T @ target[:train])
    # Standardized features have zero mean, so the intercept is the target mean.
    bias = float(target[:train].mean())
    return D2Model(mean=mean, std=std, weights=weights, bias=bias,
                   feature_names=dataset.feature_names), dataset, (train, valid)


def _save_graph(nodes: list, inputs: list, outputs: list, initializers: list, name: str,
                path) -> None:
    graph = helper.make_graph(nodes, name, inputs, outputs, initializers)
    model = helper.make_model(graph, opset_imports=[helper.make_opsetid("", 17)],
                              producer_name="seatwise")
    model.ir_version = 8
    onnx.checker.check_model(model)
    onnx.save(model, path)


def export_b3(model: B3Model, path) -> None:
    features = helper.make_tensor_value_info("features", TensorProto.FLOAT, [None, 7])
    demand = helper.make_tensor_value_info("demand", TensorProto.FLOAT, [None, 1])
    weight = numpy_helper.from_array(model.weights.reshape(7, 1).astype(np.float32), "shape")
    node = helper.make_node("Gemm", ["features", "shape"], ["demand"], alpha=1.0, beta=0.0)
    _save_graph([node], [features], [demand], [weight], "b3_demand", path)


def export_d2(model: D2Model, path) -> None:
    features = helper.make_tensor_value_info("features", TensorProto.FLOAT, [None, 13])
    probability = helper.make_tensor_value_info("probability", TensorProto.FLOAT, [None, 1])
    weight = numpy_helper.from_array(model.weights.reshape(13, 1).astype(np.float32), "weights")
    bias = numpy_helper.from_array(np.array([model.bias], dtype=np.float32), "bias")
    low = numpy_helper.from_array(np.array(0.0, dtype=np.float32), "min_value")
    high = numpy_helper.from_array(np.array(1.0, dtype=np.float32), "max_value")
    gemm = helper.make_node("Gemm", ["features", "weights", "bias"], ["raw"])
    clip = helper.make_node("Clip", ["raw", "min_value", "max_value"], ["probability"])
    _save_graph([gemm, clip], [features], [probability], [weight, bias, low, high],
                "d2_find_seat", path)


def parity_fixture(model: D2Model, dataset: data.D2Dataset, split: tuple[int, int], path) -> dict:
    test_start = int(len(dataset.labels) * config.D2_VALID_RATIO)
    raw = dataset.features[test_start:test_start + 5]
    standardized = ((raw - model.mean) / model.std).astype(np.float32)
    session = ort.InferenceSession(str(config.MODEL_DIR / "d2_find_seat.onnx"),
                                   providers=["CPUExecutionProvider"])
    expected = session.run(None, {"features": standardized})[0].ravel().tolist()
    fixture = {
        "model": "d2_find_seat.onnx",
        "model_version": config.MODEL_VERSION,
        "feature_names": model.feature_names,
        "mean": model.mean.tolist(),
        "std": model.std.tolist(),
        "features": raw.tolist(),
        "expected": expected,
        "tolerance": 0.001,
    }
    path.write_text(json.dumps(fixture, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    return fixture


def save_models() -> tuple[B3Model, D2Model, data.D2Dataset, tuple[int, int]]:
    config.MODEL_DIR.mkdir(parents=True, exist_ok=True)
    b3 = train_b3()
    d2, dataset, split = train_d2()

    export_b3(b3, config.MODEL_DIR / "b3_demand.onnx")
    (config.MODEL_DIR / "b3_contract.json").write_text(json.dumps({
        "model_version": config.B3_VERSION,
        "feature_names": b3.feature_names,
        "weights": b3.weights.tolist(),
        "level_window_days": 7,
        "trained_until": config.B3_FIT_END,
        "assumption": "prediction = level7 * dow shape; no booking/check-in labels needed",
    }, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")

    export_d2(d2, config.MODEL_DIR / "d2_find_seat.onnx")
    (config.MODEL_DIR / "d2_contract.json").write_text(json.dumps({
        "model_version": config.MODEL_VERSION,
        "feature_names": d2.feature_names,
        "mean": d2.mean.tolist(),
        "std": d2.std.tolist(),
        "weights": d2.weights.tolist(),
        "bias": d2.bias,
        "target": "availability = 1 - utilisation, clipped to [0, 1]",
        "parity": "backend/src/test/java/com/seatwise/prediction/PredictionParityTest.java",
    }, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")

    parity_fixture(d2, dataset, split, config.MODEL_DIR / "parity.json")

    p05, p95 = config.B1_STAY_MINUTES
    sigma = (math.log(p95) - math.log(p05)) / (2 * 1.6448536269514722)
    mu = (math.log(p05) + math.log(p95)) / 2
    no_show_low, no_show_high = config.B2_NO_SHOW_RATE
    (config.MODEL_DIR / "b1_b2_assumptions.json").write_text(json.dumps({
        "b1_stay_minutes": {
            "distribution": "lognormal",
            "mu": round(mu, 4),
            "sigma": round(sigma, 4),
            "median": round(math.exp(mu), 1),
            "mean": round(math.exp(mu + sigma * sigma / 2), 1),
            "p05": p05,
            "p95": p95,
            "source": "assumption, no real check-in/check-out labels",
        },
        "b2_no_show_rate": {
            "range": [no_show_low, no_show_high],
            "mean": round((no_show_low + no_show_high) / 2, 4),
            "source": "assumption, no real booking outcome labels",
        },
        "disclosure": "UI must state that B1/B2 come from assumed ranges, not observations",
    }, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    return b3, d2, dataset, split
