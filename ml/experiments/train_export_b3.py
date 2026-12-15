"""Train and export the selected B3 candidate and persistence ONNX artifacts."""

from __future__ import annotations

import json
import math
import sys
from pathlib import Path

import numpy as np
import torch
from torch import nn

ROOT = Path(__file__).resolve().parents[1]
if str(ROOT) not in sys.path:
    sys.path.insert(0, str(ROOT))
if str(ROOT / "experiments") not in sys.path:
    sys.path.insert(0, str(ROOT / "experiments"))

from b3_quantile_torch import TransformerQuantile, pinball_tensor, target_transform

OUTPUT = ROOT / "artifacts"
EXPERIMENT = OUTPUT / "b3-experiments"
DEVICE = torch.device("cuda" if torch.cuda.is_available() else "cpu")
TRAIN_END = np.datetime64("2017-09-01")
VALIDATION_END = np.datetime64("2018-09-01")
TEST_END = np.datetime64("2019-07-01")


def fit(sequence, target_features, target, indices, epochs, mean_s, std_s, mean_t,
        std_t, y_mean, y_std, seed=7):
    model = TransformerQuantile(13, 41, 28, 64, 4, 2, 0.15).to(DEVICE)
    optimizer = torch.optim.AdamW(model.parameters(), lr=1e-3, weight_decay=1e-4)
    rng = np.random.default_rng(seed)
    sequence_scaled = (sequence - mean_s) / std_s
    target_scaled = (target_features - mean_t) / std_t
    y_scaled = target_transform(target, "raw", y_mean, y_std)
    for _ in range(epochs):
        model.train()
        perm = rng.permutation(indices)
        for start in range(0, len(perm), 64):
            rows = perm[start:start + 64]
            x = torch.as_tensor(sequence_scaled[rows], device=DEVICE)
            t = torch.as_tensor(target_scaled[rows], device=DEVICE)
            y = torch.as_tensor(y_scaled[rows], device=DEVICE)
            output = model(x, t)
            p50, p90 = torch.sort(output, dim=1).values[:, 0], torch.sort(output, dim=1).values[:, 1]
            loss = pinball_tensor(p50, y, 0.5) + pinball_tensor(p90, y, 0.9)
            optimizer.zero_grad()
            loss.backward()
            torch.nn.utils.clip_grad_norm_(model.parameters(), 1.0)
            optimizer.step()
    return model


class B3Candidate(nn.Module):
    def __init__(self, model, mean_s, std_s, mean_t, std_t, y_mean, y_std,
                 shift50, shift90):
        super().__init__()
        self.model = model
        self.register_buffer("mean_s", torch.tensor(mean_s, dtype=torch.float32))
        self.register_buffer("std_s", torch.tensor(std_s, dtype=torch.float32))
        self.register_buffer("mean_t", torch.tensor(mean_t, dtype=torch.float32))
        self.register_buffer("std_t", torch.tensor(std_t, dtype=torch.float32))
        self.y_mean = float(y_mean)
        self.y_std = float(y_std)
        self.shift50 = float(shift50)
        self.shift90 = float(shift90)

    def forward(self, sequence, context, timetable_context, holiday_context):
        sequence = (sequence - self.mean_s) / self.std_s
        context = (context - self.mean_t) / self.std_t
        output = self.model(sequence, context)
        raw = torch.sort(output, dim=1).values
        p50 = raw[:, 0] * self.y_std + self.y_mean + self.shift50
        p90 = raw[:, 1] * self.y_std + self.y_mean + self.shift90
        p50 = torch.clamp(p50, min=0.0)
        p90 = torch.clamp(torch.maximum(p90, p50), min=0.0)
        unused = (timetable_context.sum(dim=1) + holiday_context.sum(dim=1)) * 0.0
        return torch.stack([p50 + unused, p90 + unused], dim=1)


class B3Persistence(nn.Module):
    def forward(self, sequence, context, timetable_context, holiday_context):
        base = torch.exp(sequence[:, -1, 0]) - 1.0
        unused = (context.sum(dim=1) + timetable_context.sum(dim=1)
                  + holiday_context.sum(dim=1)) * 0.0
        return torch.stack([base + unused, base + unused], dim=1)


def evaluate(y, p50, p90, persistence):
    p50 = np.asarray(p50)
    p90 = np.maximum(np.asarray(p90), p50)
    error = y - p50
    error90 = y - p90
    return {
        "p50_mae": float(np.mean(np.abs(error))),
        "persistence_mae": float(np.mean(np.abs(y - persistence))),
        "relative_improvement": float(1 - np.mean(np.abs(error)) / np.mean(np.abs(y - persistence))),
        "p50_pinball": float(np.mean(np.maximum(0.5 * error, -0.5 * error))),
        "p90_pinball": float(np.mean(np.maximum(0.9 * error90, -0.1 * error90))),
        "p50_coverage": float(np.mean(y <= p50)),
        "p90_coverage": float(np.mean(y <= p90)),
    }


def main() -> None:
    if not (EXPERIMENT / "data.npz").exists():
        raise SystemExit("B3 experiment data missing; run b3_quantile_data.py with the project venv first.")
    data = np.load(EXPERIMENT / "data.npz")
    sequence = data["sequence_features"].astype(np.float32)
    target_features = data["sequence_target_features"].astype(np.float32)
    y = data["sequence_y"].astype(np.float32)
    dates = data["sequence_dates"]
    train = np.flatnonzero(dates < TRAIN_END)
    validation = np.flatnonzero((dates >= TRAIN_END) & (dates < VALIDATION_END))
    full_train = np.flatnonzero(dates < VALIDATION_END)
    test = np.flatnonzero((dates >= VALIDATION_END) & (dates < TEST_END))
    mean_s = sequence[train].mean((0, 1))
    std_s = sequence[train].std((0, 1)) + 1e-6
    mean_t = target_features[train].mean(0)
    std_t = target_features[train].std(0) + 1e-6
    y_train = y[train]
    y_full = y[full_train]
    torch.manual_seed(7)
    np.random.seed(7)
    initial = fit(sequence, target_features, y, train, 120, mean_s, std_s,
                  mean_t, std_t, float(y_train.mean()), float(y_train.std()))
    initial.eval()
    with torch.no_grad():
        output = initial(
            torch.as_tensor((sequence[validation] - mean_s) / std_s, device=DEVICE),
            torch.as_tensor((target_features[validation] - mean_t) / std_t, device=DEVICE))
        raw = torch.sort(output, dim=1).values.cpu().numpy()
        val_p50 = raw[:, 0] * float(y_train.std()) + float(y_train.mean())
        val_p90 = raw[:, 1] * float(y_train.std()) + float(y_train.mean())
    shift50 = float(np.quantile(y[validation] - val_p50, 0.5))
    shift90 = float(np.quantile(y[validation] - val_p90, 0.9))
    final = fit(sequence, target_features, y, full_train, 120, mean_s, std_s,
                mean_t, std_t, float(y_full.mean()), float(y_full.std()))
    final.eval()
    with torch.no_grad():
        output = final(
            torch.as_tensor((sequence[test] - mean_s) / std_s, device=DEVICE),
            torch.as_tensor((target_features[test] - mean_t) / std_t, device=DEVICE))
        raw = torch.sort(output, dim=1).values.cpu().numpy()
        test_p50 = raw[:, 0] * float(y_full.std()) + float(y_full.mean()) + shift50
        test_p90 = raw[:, 1] * float(y_full.std()) + float(y_full.mean()) + shift90
    test_p50 = np.maximum(test_p50, 0)
    test_p90 = np.maximum(test_p90, test_p50)
    metrics = evaluate(y[test], test_p50, test_p90, data["sequence_persistence"][test])
    metrics.update({"shift_p50": shift50, "shift_p90": shift90,
                    "train_rows": int(len(train)), "validation_rows": int(len(validation)),
                    "test_rows": int(len(test))})
    (EXPERIMENT / "final_metrics.json").write_text(json.dumps(metrics, indent=2) + "\n",
                                                    encoding="utf-8")
    candidate = B3Candidate(final, mean_s, std_s, mean_t, std_t, float(y_full.mean()),
                            float(y_full.std()), shift50, shift90).to(DEVICE).eval()
    persistence = B3Persistence().to(DEVICE).eval()
    dummy_sequence = torch.zeros(1, 28, 13, device=DEVICE)
    dummy_context = torch.zeros(1, 41, device=DEVICE)
    dummy_timetable = torch.zeros(1, 7, device=DEVICE)
    dummy_holiday = torch.zeros(1, 2, device=DEVICE)
    inputs = (dummy_sequence, dummy_context, dummy_timetable, dummy_holiday)
    for model, name in ((candidate, "b3-demand-2026w51.onnx"),
                        (persistence, "b3-demand-persistence.onnx")):
        torch.onnx.export(
            model, inputs, OUTPUT / name,
            input_names=["sequence", "context", "timetable_context", "holiday_context"],
            output_names=["quantiles"], opset_version=17, dynamo=False,
            dynamic_axes={"sequence": {0: "batch"}, "context": {0: "batch"},
                          "timetable_context": {0: "batch"}, "holiday_context": {0: "batch"},
                          "quantiles": {0: "batch"}})
    print(json.dumps(metrics, indent=2))


if __name__ == "__main__":
    main()
