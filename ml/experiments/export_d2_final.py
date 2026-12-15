"""Export the calibrated D2 candidate and persistence ONNX artifacts."""

from __future__ import annotations

import json
import sys
from pathlib import Path

import numpy as np
import torch
from torch import nn

ROOT = Path(__file__).resolve().parents[1]
if str(ROOT) not in sys.path:
    sys.path.insert(0, str(ROOT))
OUTPUT = ROOT / "artifacts"
EXPERIMENT = OUTPUT / "d1-experiments"


class D2Candidate(nn.Module):
    def __init__(self, coefficients):
        super().__init__()
        self.register_buffer("mean", torch.tensor(coefficients["mean"], dtype=torch.float32))
        self.register_buffer("scale", torch.tensor(coefficients["scale"], dtype=torch.float32))
        self.register_buffer("coef", torch.tensor(coefficients["coef"], dtype=torch.float32))
        self.intercept = float(coefficients["intercept"])
        self.slope = float(coefficients["calibration_slope"])
        self.calibration_intercept = float(coefficients["calibration_intercept"])

    def forward(self, d1_quantiles, seat_context, target_features, zone_features, d1_path):
        features = torch.cat([
            d1_quantiles, seat_context, target_features, zone_features,
        ], dim=1)
        features = (features - self.mean) / self.scale
        score = features @ self.coef + self.intercept
        probability = torch.sigmoid(self.slope * score + self.calibration_intercept)
        unused = d1_path.sum(dim=(1, 2)) * 0.0
        probability = probability + unused
        return torch.stack([1.0 - probability, probability], dim=1)


class D2Persistence(nn.Module):
    def __init__(self, positive_prior):
        super().__init__()
        self.positive_prior = float(positive_prior)

    def forward(self, d1_quantiles, seat_context, target_features, zone_features, d1_path):
        unused = (d1_quantiles.sum(dim=1) + seat_context.sum(dim=1)
                  + target_features.sum(dim=1) + zone_features.sum(dim=1)
                  + d1_path.sum(dim=(1, 2))) * 0.0
        probability = torch.full_like(unused, self.positive_prior)
        return torch.stack([1.0 - probability, probability], dim=1)


def main() -> None:
    coefficients = json.loads(
        (EXPERIMENT / "d2_coefficients.json").read_text(encoding="utf-8"))
    metrics = json.loads(
        (EXPERIMENT / "d2_final_metrics.json").read_text(encoding="utf-8"))
    candidate = D2Candidate(coefficients).eval()
    persistence = D2Persistence(coefficients["positive_prior"]).eval()
    inputs = (
        torch.zeros(1, 2), torch.zeros(1, 4), torch.zeros(1,9),
        torch.zeros(1, 6), torch.zeros(1, 4, 2),
    )
    for model, name in ((candidate, "d2-find-seat-2026w51.onnx"),
                        (persistence, "d2-find-seat-persistence.onnx")):
        torch.onnx.export(
            model, inputs, OUTPUT / name,
            input_names=["d1_quantiles", "seat_context", "target_features",
                         "zone_features", "d1_path"],
            output_names=["probabilities"], opset_version=17, dynamo=False,
            dynamic_axes={"d1_quantiles": {0: "batch"}, "seat_context": {0: "batch"},
                          "target_features": {0: "batch"}, "zone_features": {0: "batch"},
                          "d1_path": {0: "batch"}, "probabilities": {0: "batch"}})
    print(json.dumps(metrics["test"], indent=2))


if __name__ == "__main__":
    main()
