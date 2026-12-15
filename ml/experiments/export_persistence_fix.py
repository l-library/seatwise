"""Re-export persistence models without dropping their reserved input heads."""

from __future__ import annotations

import sys
from pathlib import Path

import torch

ROOT = Path(__file__).resolve().parents[1]
if str(ROOT) not in sys.path:
    sys.path.insert(0, str(ROOT))
if str(ROOT / "experiments") not in sys.path:
    sys.path.insert(0, str(ROOT / "experiments"))
OUTPUT = ROOT / "artifacts"

from train_export_b3 import B3Persistence
from train_export_d1 import D1Persistence


def main() -> None:
    b3 = B3Persistence().eval()
    b3_inputs = (
        torch.zeros(1, 28, 13), torch.zeros(1, 41),
        torch.zeros(1, 7), torch.zeros(1, 2),
    )
    torch.onnx.export(
        b3, b3_inputs, OUTPUT / "b3-demand-persistence.onnx",
        input_names=["sequence", "context", "timetable_context", "holiday_context"],
        output_names=["quantiles"], opset_version=17, dynamo=False,
        dynamic_axes={"sequence": {0: "batch"}, "context": {0: "batch"},
                      "timetable_context": {0: "batch"}, "holiday_context": {0: "batch"},
                      "quantiles": {0: "batch"}})
    d1 = D1Persistence().eval()
    d1_inputs = (
        torch.zeros(1, 24, 10), torch.zeros(1, 4, 9),
        torch.zeros(1, 7), torch.zeros(1, 3),
    )
    torch.onnx.export(
        d1, d1_inputs, OUTPUT / "d1-occupancy-persistence.onnx",
        input_names=["sequence", "target_features", "zone_features", "external_context"],
        output_names=["quantiles"], opset_version=17, dynamo=False,
        dynamic_axes={"sequence": {0: "batch"}, "target_features": {0: "batch"},
                      "zone_features": {0: "batch"}, "external_context": {0: "batch"},
                      "quantiles": {0: "batch"}})


if __name__ == "__main__":
    main()
