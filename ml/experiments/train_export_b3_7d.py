"""Train and export B3-7D: an ONNX rollout of seven future daily demand ratios."""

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
if str(ROOT / "experiments") not in sys.path:
    sys.path.insert(0, str(ROOT / "experiments"))

from b3_quantile_torch import TransformerQuantile, pinball_tensor, target_transform

OUTPUT = ROOT / "artifacts"
EXPERIMENT = OUTPUT / "b3-7d-experiments"
DEVICE = torch.device("cuda" if torch.cuda.is_available() else "cpu")
HORIZON = 7
SEQUENCE = 28
SEQUENCE_DIM = 13
TARGET_DIM = 14
TRAIN_END = np.datetime64("2017-09-01")
VALIDATION_END = np.datetime64("2018-09-01")
TEST_END = np.datetime64("2019-07-01")


def rollout_raw(model, sequence, target_features, mean_s, std_s, mean_t, std_t,
                y_mean, y_std, horizons=HORIZON, return_sequence=False):
    current = sequence
    predictions = []
    for horizon in range(horizons):
        inputs = (current - mean_s) / std_s
        target = (target_features[:, horizon] - mean_t) / std_t
        output = model(inputs, target)
        ordered = torch.sort(output, dim=1).values
        p50 = torch.clamp(ordered[:, 0] * y_std + y_mean, min=0.0)
        p90 = torch.clamp(torch.maximum(ordered[:, 1] * y_std + y_mean, p50), min=0.0)
        predictions.append(torch.stack([p50, p90], dim=1))
        next_row = torch.cat([
            torch.log(1.0 + torch.clamp(p50, min=0.0)).unsqueeze(1),
            target_features[:, horizon, :12],
        ], dim=1).unsqueeze(1)
        current = torch.cat([current[:, 1:, :], next_row], dim=1)
    result = torch.stack(predictions, dim=1)
    return (result, current) if return_sequence else result


def ratios_from_raw(raw, sequence):
    demand = torch.clamp(torch.exp(sequence[:, :, 0]) - 1.0, min=0.0)
    anchor = demand.mean(dim=1, keepdim=True)
    return raw / anchor[:, None, :]


class B3SevenDayCandidate(nn.Module):
    """Normalize inputs, roll forward seven days, and return ratio quantiles."""

    def __init__(self, model, mean_s, std_s, mean_t, std_t, y_mean, y_std):
        super().__init__()
        self.model = model
        self.register_buffer("mean_s", torch.as_tensor(mean_s, dtype=torch.float32))
        self.register_buffer("std_s", torch.as_tensor(std_s, dtype=torch.float32))
        self.register_buffer("mean_t", torch.as_tensor(mean_t, dtype=torch.float32))
        self.register_buffer("std_t", torch.as_tensor(std_t, dtype=torch.float32))
        self.y_mean = float(y_mean)
        self.y_std = float(y_std)

    def forward(self, sequence, target_features, timetable_context, holiday_context):
        raw = rollout_raw(self.model, sequence, target_features, self.mean_s, self.std_s,
                          self.mean_t, self.std_t, self.y_mean, self.y_std)
        ratios = ratios_from_raw(raw, sequence)
        unused = (timetable_context.sum(dim=1) + holiday_context.sum(dim=1))[:, None, None] * 0.0
        return ratios + unused


def pinball_numpy(y, prediction, q):
    error = y - prediction
    return float(np.mean(np.maximum(q * error, (q - 1) * error)))


def metrics(ratios, target_ratios, persistence):
    p50 = ratios[:, :, 0]
    p90 = np.maximum(ratios[:, :, 1], p50)
    result = {}
    for horizon in range(HORIZON):
        error = target_ratios[:, horizon] - p50[:, horizon]
        error90 = target_ratios[:, horizon] - p90[:, horizon]
        baseline = persistence[:, horizon]
        result[f"h{horizon + 1}"] = {
            "p50_mae": float(np.mean(np.abs(error))),
            "persistence_mae": float(np.mean(np.abs(target_ratios[:, horizon] - baseline))),
            "relative_improvement": float(
                1 - np.mean(np.abs(error))
                / max(np.mean(np.abs(target_ratios[:, horizon] - baseline)), 1e-12)),
            "p50_pinball": pinball_numpy(target_ratios[:, horizon], p50[:, horizon], 0.5),
            "p90_pinball": pinball_numpy(target_ratios[:, horizon], p90[:, horizon], 0.9),
            "p50_coverage": float(np.mean(target_ratios[:, horizon] <= p50[:, horizon])),
            "p90_coverage": float(np.mean(target_ratios[:, horizon] <= p90[:, horizon])),
        }
    result["mean"] = {
        "p50_mae": float(np.mean([result[f"h{index + 1}"]["p50_mae"]
                                  for index in range(HORIZON)])),
        "persistence_mae": float(np.mean([result[f"h{index + 1}"]["persistence_mae"]
                                          for index in range(HORIZON)])),
        "relative_improvement": float(np.mean([result[f"h{index + 1}"]["relative_improvement"]
                                               for index in range(HORIZON)])),
        "p50_pinball": float(np.mean([result[f"h{index + 1}"]["p50_pinball"]
                                      for index in range(HORIZON)])),
        "p90_pinball": float(np.mean([result[f"h{index + 1}"]["p90_pinball"]
                                      for index in range(HORIZON)])),
        "p50_coverage": float(np.mean([result[f"h{index + 1}"]["p50_coverage"]
                                       for index in range(HORIZON)])),
        "p90_coverage": float(np.mean([result[f"h{index + 1}"]["p90_coverage"]
                                       for index in range(HORIZON)])),
    }
    return result


def fit(sequence, target_features, y, indices, epochs, mean_s, std_s, mean_t, std_t,
        y_mean, y_std, seed=7):
    model = TransformerQuantile(SEQUENCE_DIM, TARGET_DIM, SEQUENCE, 64, 4, 2, 0.15).to(DEVICE)
    optimizer = torch.optim.AdamW(model.parameters(), lr=1e-3, weight_decay=1e-4)
    rng = np.random.default_rng(seed)
    sequence_scaled = (sequence - mean_s) / std_s
    target_scaled = (target_features[:, 0] - mean_t) / std_t
    y_scaled = target_transform(y[:, 0], "raw", y_mean, y_std)
    for _ in range(epochs):
        model.train()
        perm = rng.permutation(indices)
        for start in range(0, len(perm), 64):
            rows = perm[start:start + 64]
            x = torch.as_tensor(sequence_scaled[rows], device=DEVICE)
            target = torch.as_tensor(target_scaled[rows], device=DEVICE)
            yb = torch.as_tensor(y_scaled[rows], device=DEVICE)
            output = model(x, target)
            ordered = torch.sort(output, dim=1).values
            loss = (pinball_tensor(ordered[:, 0], yb, 0.5)
                    + pinball_tensor(ordered[:, 1], yb, 0.9))
            optimizer.zero_grad()
            loss.backward()
            torch.nn.utils.clip_grad_norm_(model.parameters(), 1.0)
            optimizer.step()
    return model


def predict_ratio(model, sequence, target_features, mean_s, std_s, mean_t, std_t,
                  y_mean, y_std):
    model.eval()
    with torch.no_grad():
        raw = rollout_raw(
            model,
            torch.as_tensor(sequence, device=DEVICE),
            torch.as_tensor(target_features, device=DEVICE),
            torch.as_tensor(mean_s, device=DEVICE),
            torch.as_tensor(std_s, device=DEVICE),
            torch.as_tensor(mean_t, device=DEVICE),
            torch.as_tensor(std_t, device=DEVICE),
            y_mean, y_std,
        )
        ratios = ratios_from_raw(raw, torch.as_tensor(sequence, device=DEVICE))
    return ratios.cpu().numpy()


def main() -> None:
    if not (EXPERIMENT / "data.npz").exists():
        raise SystemExit("B3-7D data missing; run b3_7d_quantile_data.py first.")
    data = np.load(EXPERIMENT / "data.npz")
    sequence = data["sequence_features"].astype(np.float32)
    target_features = data["target_features"].astype(np.float32)
    y = data["targets"].astype(np.float32)
    target_ratios = data["target_ratios"].astype(np.float32)
    target_dates = data["target_dates"]
    persistence_flat = data["persistence_flat"].astype(np.float32)
    persistence_weekly = data["persistence_weekly"].astype(np.float32)
    train = np.flatnonzero(target_dates[:, -1] < TRAIN_END)
    validation = np.flatnonzero(
        (target_dates[:, 0] >= TRAIN_END) & (target_dates[:, -1] < VALIDATION_END))
    full_train = np.flatnonzero(target_dates[:, -1] < VALIDATION_END)
    test = np.flatnonzero(
        (target_dates[:, 0] >= VALIDATION_END) & (target_dates[:, -1] < TEST_END))
    mean_s = sequence[train].mean((0, 1))
    std_s = sequence[train].std((0, 1)) + 1e-6
    mean_t = target_features[train].mean((0, 1))
    std_t = target_features[train].std((0, 1)) + 1e-6
    y_mean = float(y[train, 0].mean())
    y_std = float(y[train, 0].std())
    torch.manual_seed(7)
    np.random.seed(7)
    model = fit(sequence, target_features, y, train, 80,
                mean_s, std_s, mean_t, std_t, y_mean, y_std)
    model.eval()
    validation_ratios = predict_ratio(
        model, sequence[validation], target_features[validation],
        mean_s, std_s, mean_t, std_t, y_mean, y_std)
    if not np.array_equal(validation_ratios, predict_ratio(
            model, sequence[validation], target_features[validation],
            mean_s, std_s, mean_t, std_t, y_mean, y_std)):
        raise RuntimeError("B3-7D eval-mode rollout is not deterministic")
    validation_metrics = metrics(
        validation_ratios, target_ratios[validation], persistence_flat[validation])
    validation_weekly_metrics = metrics(
        validation_ratios, target_ratios[validation], persistence_weekly[validation])
    full_y_mean = float(y[full_train, 0].mean())
    full_y_std = float(y[full_train, 0].std())
    final = fit(sequence, target_features, y, full_train, 80,
                mean_s, std_s, mean_t, std_t, full_y_mean, full_y_std)
    final.eval()
    test_ratios = predict_ratio(
        final, sequence[test], target_features[test],
        mean_s, std_s, mean_t, std_t, full_y_mean, full_y_std)
    test_metrics = metrics(test_ratios, target_ratios[test], persistence_flat[test])
    test_weekly_metrics = metrics(test_ratios, target_ratios[test], persistence_weekly[test])
    report = {
        "validation": validation_metrics,
        "validation_weekly_persistence": validation_weekly_metrics,
        "test": test_metrics,
        "test_weekly_persistence": test_weekly_metrics,
        "train_rows": int(len(train)),
        "validation_rows": int(len(validation)),
        "test_rows": int(len(test)),
        "target": "future daily demand / mean(previous 28 days)",
        "horizon": HORIZON,
        "test_window": ["2018-09-01", "2019-06-30"],
    }
    (EXPERIMENT / "final_metrics.json").write_text(
        json.dumps(report, indent=2) + "\n", encoding="utf-8")
    candidate = B3SevenDayCandidate(
        final, mean_s, std_s, mean_t, std_t, full_y_mean, full_y_std).to(DEVICE).eval()
    dummy_sequence = torch.zeros(1, SEQUENCE, SEQUENCE_DIM, device=DEVICE)
    dummy_target = torch.zeros(1, HORIZON, TARGET_DIM, device=DEVICE)
    dummy_timetable = torch.zeros(1, 7, device=DEVICE)
    dummy_holiday = torch.zeros(1, 2, device=DEVICE)
    torch.onnx.export(
        candidate,
        (dummy_sequence, dummy_target, dummy_timetable, dummy_holiday),
        OUTPUT / "b3-demand-7d-2026w51.onnx",
        input_names=["sequence", "target_features", "timetable_context", "holiday_context"],
        output_names=["quantiles"],
        opset_version=17,
        dynamo=False,
        dynamic_axes={
            "sequence": {0: "batch"},
            "target_features": {0: "batch"},
            "timetable_context": {0: "batch"},
            "holiday_context": {0: "batch"},
            "quantiles": {0: "batch"},
        },
    )
    print(json.dumps(report, indent=2))


if __name__ == "__main__":
    main()
