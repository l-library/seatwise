"""D1 experiments: direct multi-horizon and autoregressive quantile transformers."""

from __future__ import annotations

import json
import math
import sys
import time
from pathlib import Path

import numpy as np
import torch
from torch import nn

ROOT = Path(__file__).resolve().parents[1]
if str(ROOT / "experiments") not in sys.path:
    sys.path.insert(0, str(ROOT / "experiments"))
from d1_quantile_data import split_masks
OUTPUT = ROOT / "artifacts" / "d1-experiments"
DEVICE = torch.device("cuda" if torch.cuda.is_available() else "cpu")
HORIZON = 4


def pinball(y: np.ndarray, prediction: np.ndarray, q: float) -> float:
    error = y - prediction
    return float(np.mean(np.maximum(q * error, (q - 1) * error)))


def evaluate(y: np.ndarray, prediction: np.ndarray, persistence: np.ndarray) -> dict:
    """y and prediction are already shaped [N, H]; prediction has 2 quantiles."""
    result = {}
    for horizon in range(y.shape[1]):
        p50 = np.sort(prediction[:, horizon, 0])
        p90 = np.sort(prediction[:, horizon, 1])
        # Sorting would break the row alignment; enforce elementwise instead.
        p50 = prediction[:, horizon, 0]
        p90 = np.maximum(prediction[:, horizon, 1], p50)
        result[f"h{horizon + 1}"] = {
            "p50_mae": float(np.mean(np.abs(y[:, horizon] - p50))),
            "persistence_mae": float(np.mean(np.abs(y[:, horizon] - persistence))),
            "p50_relative_improvement": float(
                1 - np.mean(np.abs(y[:, horizon] - p50))
                / np.mean(np.abs(y[:, horizon] - persistence))),
            "p50_pinball": pinball(y[:, horizon], p50, 0.5),
            "p90_pinball": pinball(y[:, horizon], p90, 0.9),
            "p50_coverage": float(np.mean(y[:, horizon] <= p50)),
            "p90_coverage": float(np.mean(y[:, horizon] <= p90)),
            "mean_interval_width": float(np.mean(p90 - p50)),
        }
    return result


def loss(prediction: torch.Tensor, target: torch.Tensor) -> torch.Tensor:
    p50, p90 = torch.sort(prediction, dim=2).values[:, :, 0], torch.sort(prediction, dim=2).values[:, :, 1]
    error = target - p50
    q50 = torch.maximum(0.5 * error, (0.5 - 1) * error)
    error90 = target - p90
    q90 = torch.maximum(0.9 * error90, (0.9 - 1) * error90)
    return q50.mean() + q90.mean()


class D1Transformer(nn.Module):
    def __init__(self, sequence_dim: int, target_dim: int, zone_dim: int, horizons: int,
                 d_model: int, heads: int, layers: int, dropout: float):
        super().__init__()
        self.input = nn.Linear(sequence_dim, d_model)
        self.position = nn.Parameter(torch.randn(1, 24, d_model) * 0.02)
        encoder_layer = nn.TransformerEncoderLayer(
            d_model=d_model, nhead=heads, dim_feedforward=d_model * 2,
            dropout=dropout, batch_first=True, norm_first=True)
        self.encoder = nn.TransformerEncoder(encoder_layer, num_layers=layers)
        self.heads = nn.ModuleList([
            nn.Sequential(
                nn.LayerNorm(d_model + target_dim + zone_dim),
                nn.Linear(d_model + target_dim + zone_dim, d_model),
                nn.ReLU(),
                nn.Dropout(dropout),
                nn.Linear(d_model, 2),
            )
            for _ in range(horizons)
        ])

    def forward(self, sequence, target_features, zone_features, base):
        hidden = self.input(sequence) + self.position[:, :sequence.size(1)]
        context = self.encoder(hidden)[:, -1, :]
        output = []
        for horizon, head in enumerate(self.heads):
            joined = torch.cat([context, target_features[:, horizon], zone_features], dim=1)
            output.append(head(joined))
        raw = torch.stack(output, dim=1)
        return (raw + base[:, None, None]).clamp(0, 1)


def rollout(model, sequence, target_features, zone_features, horizons: int):
    current = sequence.clone()
    output = []
    for horizon in range(horizons):
        step = model(current, target_features[:, horizon:horizon + 1], zone_features,
                     current[:, -1, 0])
        output.append(step)
        median = step[:, 0, 0:1]
        next_step = torch.cat([median, target_features[:, horizon]], dim=1).unsqueeze(1)
        current = torch.cat([current[:, 1:, :], next_step], dim=1)
    return torch.cat(output, dim=1)


def prepare():
    data = np.load(OUTPUT / "data.npz")
    zone_features = data["zone_features"].astype(np.float32).copy()
    zone_features[:, -1] /= 100.0
    sequence = data["sequence"].astype(np.float32)
    target_features = data["target_features"].astype(np.float32)
    target = data["target"].astype(np.float32)
    persistence = data["persistence"].astype(np.float32)
    dates = data["dates"]
    return {
        "sequence": sequence,
        "target_features": target_features,
        "zone_features": zone_features,
        "target": target,
        "persistence": persistence,
        "dates": dates,
        "label_end": data["label_end"],
    }


def train_one(data, config: dict, mode: str, seed: int, train_mask, validation_mask,
              refit_mask=None, save_prefix: str | None = None, test_mask=None) -> dict:
    torch.manual_seed(seed)
    np.random.seed(seed)
    horizons = HORIZON if mode == "direct" else 1
    model = D1Transformer(
        data["sequence"].shape[2], data["target_features"].shape[2],
        data["zone_features"].shape[1], horizons, config["d_model"],
        config["heads"], config["layers"], config["dropout"]).to(DEVICE)
    optimizer = torch.optim.AdamW(model.parameters(), lr=config["lr"], weight_decay=1e-4)
    train_idx = np.flatnonzero(train_mask)
    val_idx = np.flatnonzero(validation_mask)
    batch = config["batch"]
    rng = np.random.default_rng(seed)
    best = math.inf
    best_epoch = 0
    best_state = None
    for epoch in range(1, config["epochs"] + 1):
        model.train()
        perm = rng.permutation(train_idx)
        for start in range(0, len(perm), batch):
            index = perm[start:start + batch]
            x = torch.as_tensor(data["sequence"][index], device=DEVICE)
            tf = torch.as_tensor(data["target_features"][index, :horizons], device=DEVICE)
            zf = torch.as_tensor(data["zone_features"][index], device=DEVICE)
            y = torch.as_tensor(data["target"][index, :horizons], device=DEVICE)
            prediction = model(x, tf, zf, x[:, -1, 0])
            objective = loss(prediction, y)
            optimizer.zero_grad()
            objective.backward()
            torch.nn.utils.clip_grad_norm_(model.parameters(), 1.0)
            optimizer.step()
        model.eval()
        with torch.no_grad():
            x = torch.as_tensor(data["sequence"][val_idx], device=DEVICE)
            tf = torch.as_tensor(data["target_features"][val_idx, :horizons], device=DEVICE)
            zf = torch.as_tensor(data["zone_features"][val_idx], device=DEVICE)
            if mode == "direct":
                prediction = model(x, tf, zf, x[:, -1, 0]).cpu().numpy()
            else:
                prediction = rollout(model, x, torch.as_tensor(
                    data["target_features"][val_idx], device=DEVICE), zf, HORIZON).cpu().numpy()
            y = data["target"][val_idx]
            val_metrics = evaluate(y, prediction, data["persistence"][val_idx])
            val_loss = sum(
                val_metrics[f"h{horizon}"]["p50_pinball"]
                + val_metrics[f"h{horizon}"]["p90_pinball"]
                for horizon in range(1, HORIZON + 1))
        if val_loss < best:
            best = val_loss
            best_epoch = epoch
            best_state = {key: value.detach().cpu().clone() for key, value in model.state_dict().items()}
        elif epoch - best_epoch >= config["patience"]:
            break

    model.load_state_dict(best_state)

    def predict(indices, final_model, horizon_steps):
        with torch.no_grad():
            x = torch.as_tensor(data["sequence"][indices], device=DEVICE)
            tf = torch.as_tensor(data["target_features"][indices], device=DEVICE)
            zf = torch.as_tensor(data["zone_features"][indices], device=DEVICE)
            if mode == "direct":
                return final_model(x, tf[:, :horizon_steps], zf, x[:, -1, 0]).cpu().numpy()
            return rollout(final_model, x, tf, zf, horizon_steps).cpu().numpy()

    validation_prediction = predict(val_idx, model, HORIZON)
    validation_metrics = evaluate(data["target"][val_idx], validation_prediction,
                                  data["persistence"][val_idx])
    test_metrics = None
    test_prediction = None
    if refit_mask is not None:
        train_final = model
        if refit_mask is not train_mask:
            train_final = D1Transformer(
                data["sequence"].shape[2], data["target_features"].shape[2],
                data["zone_features"].shape[1], horizons, config["d_model"],
                config["heads"], config["layers"], config["dropout"]).to(DEVICE)
            train_final.load_state_dict(best_state)
            optimizer = torch.optim.AdamW(train_final.parameters(), lr=config["lr"], weight_decay=1e-4)
            rng = np.random.default_rng(seed)
            final_idx = np.flatnonzero(refit_mask)
            for _ in range(max(1, best_epoch)):
                train_final.train()
                perm = rng.permutation(final_idx)
                for start in range(0, len(perm), batch):
                    index = perm[start:start + batch]
                    x = torch.as_tensor(data["sequence"][index], device=DEVICE)
                    tf = torch.as_tensor(data["target_features"][index, :horizons], device=DEVICE)
                    zf = torch.as_tensor(data["zone_features"][index], device=DEVICE)
                    y = torch.as_tensor(data["target"][index, :horizons], device=DEVICE)
                    objective = loss(train_final(x, tf, zf, x[:, -1, 0]), y)
                    optimizer.zero_grad()
                    objective.backward()
                    torch.nn.utils.clip_grad_norm_(train_final.parameters(), 1.0)
                    optimizer.step()
        test_idx = np.flatnonzero(
            test_mask if test_mask is not None else (~train_mask & ~validation_mask))
        test_prediction = predict(test_idx, train_final, HORIZON)
        test_metrics = evaluate(data["target"][test_idx], test_prediction,
                                data["persistence"][test_idx])
        if save_prefix:
            np.savez_compressed(
                OUTPUT / f"{save_prefix}.npz",
                validation_p50=validation_prediction[:, :, 0],
                validation_p90=validation_prediction[:, :, 1],
                validation_target=data["target"][val_idx],
                validation_persistence=data["persistence"][val_idx],
                validation_target_features=data["target_features"][val_idx, 0],
                validation_zone_features=data["zone_features"][val_idx],
                test_p50=test_prediction[:, :, 0],
                test_p90=test_prediction[:, :, 1],
                test_target=data["target"][test_idx],
                test_persistence=data["persistence"][test_idx],
                test_target_features=data["target_features"][test_idx, 0],
                test_zone_features=data["zone_features"][test_idx],
                run_idx=test_idx,
            )
    return {"best_epoch": best_epoch, "validation": validation_metrics, "test": test_metrics}


def main() -> None:
    data = prepare()
    with (OUTPUT / "features.json").open(encoding="utf-8") as handle:
        meta = json.load(handle)
    masks = split_masks(data["dates"], data["label_end"], meta)
    train_mask = masks["train"]
    validation_mask = masks["validation"]
    refit_mask = masks["full_train"]
    config = {"d_model": 48, "heads": 4, "layers": 2, "dropout": 0.1,
              "lr": 1e-3, "batch": 256, "epochs": 60, "patience": 8}
    results = {}
    for mode, prefix in (("direct", "d1_direct"), ("ar", "d1_ar")):
        started = time.time()
        result = train_one(data, config, mode, seed=7, train_mask=train_mask,
                           validation_mask=validation_mask, refit_mask=refit_mask,
                           save_prefix=prefix, test_mask=masks["test"])
        results[mode] = result
        print(mode, result, f"{time.time() - started:.1f}s", flush=True)
    (OUTPUT / "metrics.json").write_text(json.dumps(results, indent=2) + "\n", encoding="utf-8")


if __name__ == "__main__":
    main()
