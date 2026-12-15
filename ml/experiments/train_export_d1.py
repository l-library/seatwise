"""Train and export the selected D1 autoregressive candidate and persistence ONNX."""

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

from d1_quantile_torch import D1Transformer, evaluate, loss, rollout

OUTPUT = ROOT / "artifacts"
EXPERIMENT = OUTPUT / "d1-experiments"
DEVICE = torch.device("cuda" if torch.cuda.is_available() else "cpu")
HORIZON = 4


def training_data():
    data = np.load(EXPERIMENT / "data.npz")
    sequence = data["sequence"].astype(np.float32).copy()
    target_features = data["target_features"].astype(np.float32).copy()
    sequence[..., 10:] = 0.0
    target_features[..., 9:] = 0.0
    zone_features = data["zone_features"].astype(np.float32).copy()
    zone_features[:, -1] /= 100.0
    target = data["target"].astype(np.float32)
    persistence = data["persistence"].astype(np.float32)
    dates = data["dates"]
    meta = json.loads((EXPERIMENT / "features.json").read_text(encoding="utf-8"))
    validation_start = np.datetime64(meta["validation_start"][:10])
    test_start = np.datetime64(meta["test_start"][:10])
    return {
        "sequence": sequence,
        "target_features": target_features,
        "zone_features": zone_features,
        "target": target,
        "persistence": persistence,
        "dates": dates,
        "train": dates < validation_start,
        "validation": (dates >= validation_start) & (dates < test_start),
        "full_train": dates < test_start,
        "test": dates >= test_start,
    }


def train_one(data, config, seed=7):
    torch.manual_seed(seed)
    np.random.seed(seed)
    train_idx = np.flatnonzero(data["train"])
    val_idx = np.flatnonzero(data["validation"])
    full_idx = np.flatnonzero(data["full_train"])
    test_idx = np.flatnonzero(data["test"])

    def new_model():
        return D1Transformer(13, 12, 7, 1, config["d_model"], config["heads"],
                             config["layers"], config["dropout"]).to(DEVICE)

    model = new_model()
    optimizer = torch.optim.AdamW(model.parameters(), lr=config["lr"], weight_decay=1e-4)
    rng = np.random.default_rng(seed)
    best = math.inf
    best_epoch = 0
    best_state = None
    for epoch in range(1, config["epochs"] + 1):
        model.train()
        perm = rng.permutation(train_idx)
        for start in range(0, len(perm), config["batch"]):
            rows = perm[start:start + config["batch"]]
            x = torch.as_tensor(data["sequence"][rows], device=DEVICE)
            tf = torch.as_tensor(data["target_features"][rows, :1], device=DEVICE)
            zf = torch.as_tensor(data["zone_features"][rows], device=DEVICE)
            y = torch.as_tensor(data["target"][rows, :1], device=DEVICE)
            objective = loss(model(x, tf, zf, x[:, -1, 0]), y)
            optimizer.zero_grad()
            objective.backward()
            torch.nn.utils.clip_grad_norm_(model.parameters(), 1.0)
            optimizer.step()
        model.eval()
        with torch.no_grad():
            x = torch.as_tensor(data["sequence"][val_idx], device=DEVICE)
            tf = torch.as_tensor(data["target_features"][val_idx], device=DEVICE)
            zf = torch.as_tensor(data["zone_features"][val_idx], device=DEVICE)
            prediction = rollout(model, x, tf, zf, HORIZON).cpu().numpy()
            metrics = evaluate(data["target"][val_idx], prediction, data["persistence"][val_idx])
            val_loss = sum(
                metrics[f"h{horizon}"]["p50_pinball"] + metrics[f"h{horizon}"]["p90_pinball"]
                for horizon in range(1, HORIZON + 1))
        if val_loss < best:
            best = val_loss
            best_epoch = epoch
            best_state = {key: value.detach().cpu().clone()
                          for key, value in model.state_dict().items()}
        elif epoch - best_epoch >= config["patience"]:
            break
    model.load_state_dict(best_state)
    model.eval()
    with torch.no_grad():
        validation_prediction = rollout(
            model, torch.as_tensor(data["sequence"][val_idx], device=DEVICE),
            torch.as_tensor(data["target_features"][val_idx], device=DEVICE),
            torch.as_tensor(data["zone_features"][val_idx], device=DEVICE),
            HORIZON).cpu().numpy()
    final = new_model()
    final.load_state_dict(best_state)
    optimizer = torch.optim.AdamW(final.parameters(), lr=config["lr"], weight_decay=1e-4)
    rng = np.random.default_rng(seed)
    for _ in range(max(1, best_epoch)):
        final.train()
        perm = rng.permutation(full_idx)
        for start in range(0, len(perm), config["batch"]):
            rows = perm[start:start + config["batch"]]
            x = torch.as_tensor(data["sequence"][rows], device=DEVICE)
            tf = torch.as_tensor(data["target_features"][rows, :1], device=DEVICE)
            zf = torch.as_tensor(data["zone_features"][rows], device=DEVICE)
            y = torch.as_tensor(data["target"][rows, :1], device=DEVICE)
            objective = loss(final(x, tf, zf, x[:, -1, 0]), y)
            optimizer.zero_grad()
            objective.backward()
            torch.nn.utils.clip_grad_norm_(final.parameters(), 1.0)
            optimizer.step()
    final.eval()
    with torch.no_grad():
        test_prediction = rollout(
            final, torch.as_tensor(data["sequence"][test_idx], device=DEVICE),
            torch.as_tensor(data["target_features"][test_idx], device=DEVICE),
            torch.as_tensor(data["zone_features"][test_idx], device=DEVICE),
            HORIZON).cpu().numpy()
    metrics = {
        "best_epoch": best_epoch,
        "validation": evaluate(data["target"][val_idx], validation_prediction,
                               data["persistence"][val_idx]),
        "test": evaluate(data["target"][test_idx], test_prediction,
                         data["persistence"][test_idx]),
    }
    np.savez_compressed(
        EXPERIMENT / "final_predictions.npz",
        validation_p50=validation_prediction[:, :, 0],
        validation_p90=validation_prediction[:, :, 1],
        validation_target=data["target"][val_idx],
        validation_target_features=data["target_features"][val_idx],
        validation_zone_features=data["zone_features"][val_idx],
        test_p50=test_prediction[:, :, 0],
        test_p90=test_prediction[:, :, 1],
        test_target=data["target"][test_idx],
        test_target_features=data["target_features"][test_idx],
        test_zone_features=data["zone_features"][test_idx],
    )
    return final, metrics


class D1Candidate(nn.Module):
    def __init__(self, model):
        super().__init__()
        self.model = model

    def forward(self, sequence, target_features, zone_features, external_context):
        padded_sequence = torch.cat(
            [sequence, torch.zeros_like(sequence[:, :, :1]).expand(-1, -1, 3)], dim=2)
        padded_targets = torch.cat(
            [target_features, torch.zeros_like(target_features[:, :, :1]).expand(-1, -1, 3)], dim=2)
        output = rollout(self.model, padded_sequence, padded_targets, zone_features, HORIZON)
        unused = external_context.sum(dim=1)[:, None, None] * 0.0
        return output + unused


class D1Persistence(nn.Module):
    def forward(self, sequence, target_features, zone_features, external_context):
        base = sequence[:, -1, 0].view(-1, 1, 1)
        output = base.expand(-1, HORIZON, 2)
        unused = (target_features.sum(dim=(1, 2)) + zone_features.sum(dim=1)
                  + external_context.sum(dim=1))[:, None, None] * 0.0
        return output + unused


def main() -> None:
    data = training_data()
    config = {"d_model": 48, "heads": 4, "layers": 2, "dropout": 0.1,
              "lr": 1e-3, "batch": 256, "epochs": 60, "patience": 8}
    final, metrics = train_one(data, config, seed=7)
    candidate = D1Candidate(final).to(DEVICE).eval()
    persistence = D1Persistence().to(DEVICE).eval()
    inputs = (
        torch.zeros(1, 24, 10, device=DEVICE),
        torch.zeros(1, HORIZON, 9, device=DEVICE),
        torch.zeros(1, 7, device=DEVICE),
        torch.zeros(1, 3, device=DEVICE),
    )
    for model, name in ((candidate, "d1-occupancy-2026w51.onnx"),
                        (persistence, "d1-occupancy-persistence.onnx")):
        torch.onnx.export(
            model, inputs, OUTPUT / name,
            input_names=["sequence", "target_features", "zone_features", "external_context"],
            output_names=["quantiles"], opset_version=17, dynamo=False,
            dynamic_axes={"sequence": {0: "batch"}, "target_features": {0: "batch"},
                          "zone_features": {0: "batch"}, "external_context": {0: "batch"},
                          "quantiles": {0: "batch"}})
    (EXPERIMENT / "final_metrics.json").write_text(
        json.dumps(metrics, indent=2) + "\n", encoding="utf-8")
    print(json.dumps(metrics, indent=2))


if __name__ == "__main__":
    main()
