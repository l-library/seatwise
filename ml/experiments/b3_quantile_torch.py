"""Neural B3 quantile experiments: MLP and sequence Transformer."""

from __future__ import annotations

import json
import math
import time
from pathlib import Path

import numpy as np
import torch
from torch import nn

ROOT = Path(__file__).resolve().parents[1]
OUTPUT = ROOT / "artifacts" / "b3-experiments"
DEVICE = torch.device("cuda" if torch.cuda.is_available() else "cpu")
TRAIN_END = np.datetime64("2017-09-01")
VALIDATION_END = np.datetime64("2018-09-01")
TEST_END = np.datetime64("2019-07-01")


def pinball(y: np.ndarray, prediction: np.ndarray, q: float) -> float:
    error = y - prediction
    return float(np.mean(np.maximum(q * error, (q - 1) * error)))


def evaluate(y: np.ndarray, p50: np.ndarray, p90: np.ndarray, persistence: np.ndarray) -> dict:
    p50 = np.asarray(p50)
    p90 = np.maximum(np.asarray(p90), p50)
    return {
        "p50_mae": float(np.mean(np.abs(y - p50))),
        "persistence_mae": float(np.mean(np.abs(y - persistence))),
        "p50_relative_improvement": float(1 - np.mean(np.abs(y - p50)) / np.mean(np.abs(y - persistence))),
        "p10_pinball": pinball(y, p50, 0.1),
        "p50_pinball": pinball(y, p50, 0.5),
        "p90_pinball": pinball(y, p90, 0.9),
        "p50_coverage": float(np.mean(y <= p50)),
        "p90_coverage": float(np.mean(y <= p90)),
        "mean_interval_width": float(np.mean(p90 - p50)),
    }


def target_transform(y: np.ndarray, mode: str, mean: float, std: float) -> np.ndarray:
    if mode == "log":
        return (np.log1p(y) - mean) / std
    return (y - mean) / std


def target_inverse(z: np.ndarray, mode: str, mean: float, std: float) -> np.ndarray:
    value = z * std + mean
    if mode == "log":
        return np.maximum(0.0, np.expm1(value))
    return value


def pinball_tensor(prediction, target, q: float):
    error = target - prediction
    return torch.maximum(q * error, (q - 1) * error).mean()


class MLP(nn.Module):
    def __init__(self, input_dim: int, hidden: tuple[int, int], dropout: float):
        super().__init__()
        self.network = nn.Sequential(
            nn.Linear(input_dim, hidden[0]),
            nn.ReLU(),
            nn.Dropout(dropout),
            nn.Linear(hidden[0], hidden[1]),
            nn.ReLU(),
            nn.Linear(hidden[1], 2),
        )

    def forward(self, features):
        return self.network(features)


class TransformerQuantile(nn.Module):
    def __init__(self, sequence_dim: int, target_dim: int, sequence_length: int,
                 d_model: int, heads: int, layers: int, dropout: float):
        super().__init__()
        self.input = nn.Linear(sequence_dim, d_model)
        self.position = nn.Parameter(torch.randn(1, sequence_length, d_model) * 0.02)
        encoder_layer = nn.TransformerEncoderLayer(
            d_model=d_model, nhead=heads, dim_feedforward=d_model * 2,
            dropout=dropout, batch_first=True, norm_first=True)
        self.encoder = nn.TransformerEncoder(encoder_layer, num_layers=layers)
        self.head = nn.Sequential(
            nn.LayerNorm(d_model + target_dim),
            nn.Linear(d_model + target_dim, d_model),
            nn.ReLU(),
            nn.Dropout(dropout),
            nn.Linear(d_model, 2),
        )

    def forward(self, sequence, target_features):
        hidden = self.input(sequence) + self.position[:, :sequence.size(1)]
        encoded = self.encoder(hidden)
        last = encoded[:, -1, :]
        return self.head(torch.cat([last, target_features], dim=1))


def prepare():
    data = np.load(OUTPUT / "data.npz")
    dates = data["tabular_dates"]
    masks = {
        "train": dates < TRAIN_END,
        "validation": (dates >= TRAIN_END) & (dates < VALIDATION_END),
        "test": (dates >= VALIDATION_END) & (dates < TEST_END),
        "full_train": dates < VALIDATION_END,
    }
    return data, masks


def run_mlp(data, masks, config: dict, seed: int) -> dict:
    torch.manual_seed(seed)
    np.random.seed(seed)
    x = data["tabular_features"].astype(np.float32)
    y = data["tabular_y"].astype(np.float32)
    persistence = data["tabular_persistence"].astype(np.float32)
    train = masks["train"]
    full_train = masks["full_train"]
    mean_x = x[train].mean(0)
    std_x = x[train].std(0) + 1e-6
    x_scaled = (x - mean_x) / std_x
    y_train_source = y[train]
    target_mode = config["target"]
    y_mean = float(np.mean(np.log1p(y_train_source))) if target_mode == "log" else float(y_train_source.mean())
    y_std = float(np.std(np.log1p(y_train_source))) if target_mode == "log" else float(y_train_source.std())
    y_scaled = target_transform(y, target_mode, y_mean, y_std)
    model = MLP(x.shape[1], tuple(config["hidden"]), config["dropout"]).to(DEVICE)
    train_indices = np.flatnonzero(train)
    val_indices = np.flatnonzero(masks["validation"])
    full_indices = np.flatnonzero(full_train)
    optimizer = torch.optim.AdamW(model.parameters(), lr=config["lr"], weight_decay=1e-4)
    batch = config["batch"]
    rng = np.random.default_rng(seed)
    best = math.inf
    best_epoch = 0
    best_state = None
    for epoch in range(1, config["epochs"] + 1):
        model.train()
        perm = rng.permutation(train_indices)
        for start in range(0, len(perm), batch):
            index = perm[start:start + batch]
            xb = torch.as_tensor(x_scaled[index], device=DEVICE)
            yb = torch.as_tensor(y_scaled[index], device=DEVICE)
            output = model(xb)
            p50, p90 = torch.sort(output, dim=1).values[:, 0], torch.sort(output, dim=1).values[:, 1]
            loss = pinball_tensor(p50, yb, 0.5) + pinball_tensor(p90, yb, 0.9)
            optimizer.zero_grad()
            loss.backward()
            torch.nn.utils.clip_grad_norm_(model.parameters(), 1.0)
            optimizer.step()
        model.eval()
        with torch.no_grad():
            output = model(torch.as_tensor(x_scaled[val_indices], device=DEVICE))
            p50, p90 = torch.sort(output, dim=1).values[:, 0], torch.sort(output, dim=1).values[:, 1]
            p50_np = target_inverse(p50.cpu().numpy(), target_mode, y_mean, y_std)
            p90_np = target_inverse(p90.cpu().numpy(), target_mode, y_mean, y_std)
            val_loss = pinball(y[val_indices], p50_np, 0.5) + pinball(y[val_indices], p90_np, 0.9)
        if val_loss < best:
            best = val_loss
            best_epoch = epoch
            best_state = {key: value.detach().cpu().clone() for key, value in model.state_dict().items()}
        elif epoch - best_epoch >= config["patience"]:
            break

    model.load_state_dict(best_state)
    # Refit one final model on the complete pre-test period with the selected
    # epoch count; this keeps the untouched test window clean.
    torch.manual_seed(seed)
    y_full_source = y[full_train]
    if target_mode == "log":
        y_mean = float(np.mean(np.log1p(y_full_source)))
        y_std = float(np.std(np.log1p(y_full_source)))
    else:
        y_mean = float(y_full_source.mean())
        y_std = float(y_full_source.std())
    y_scaled = target_transform(y, target_mode, y_mean, y_std)
    final = MLP(x.shape[1], tuple(config["hidden"]), config["dropout"]).to(DEVICE)
    optimizer = torch.optim.AdamW(final.parameters(), lr=config["lr"], weight_decay=1e-4)
    rng = np.random.default_rng(seed)
    for epoch in range(max(1, best_epoch)):
        final.train()
        perm = rng.permutation(full_indices)
        for start in range(0, len(perm), batch):
            index = perm[start:start + batch]
            xb = torch.as_tensor(x_scaled[index], device=DEVICE)
            yb = torch.as_tensor(y_scaled[index], device=DEVICE)
            output = final(xb)
            p50, p90 = torch.sort(output, dim=1).values[:, 0], torch.sort(output, dim=1).values[:, 1]
            loss = pinball_tensor(p50, yb, 0.5) + pinball_tensor(p90, yb, 0.9)
            optimizer.zero_grad()
            loss.backward()
            torch.nn.utils.clip_grad_norm_(final.parameters(), 1.0)
            optimizer.step()
    final.eval()
    test_indices = np.flatnonzero(masks["test"])
    with torch.no_grad():
        output = final(torch.as_tensor(x_scaled[test_indices], device=DEVICE))
        p50, p90 = torch.sort(output, dim=1).values[:, 0], torch.sort(output, dim=1).values[:, 1]
        p50_np = target_inverse(p50.cpu().numpy(), target_mode, y_mean, y_std)
        p90_np = target_inverse(p90.cpu().numpy(), target_mode, y_mean, y_std)
    return {
        "best_epoch": best_epoch,
        "best_validation_pinball": best,
        "test": evaluate(y[test_indices], p50_np, p90_np, persistence[test_indices]),
    }


def run_transformer(data, masks, config: dict, seed: int,
        return_predictions: bool = False) -> dict:
    torch.manual_seed(seed)
    np.random.seed(seed)
    sequence = data["sequence_features"].astype(np.float32)
    target_features = data["sequence_target_features"].astype(np.float32)
    y = data["sequence_y"].astype(np.float32)
    persistence = data["sequence_persistence"].astype(np.float32)
    dates = data["sequence_dates"]
    train = dates < TRAIN_END
    validation = (dates >= TRAIN_END) & (dates < VALIDATION_END)
    full_train = dates < VALIDATION_END
    test = (dates >= VALIDATION_END) & (dates < TEST_END)
    train_idx = np.flatnonzero(train)
    val_idx = np.flatnonzero(validation)
    full_idx = np.flatnonzero(full_train)
    test_idx = np.flatnonzero(test)
    mean_s = sequence[train].mean((0, 1))
    std_s = sequence[train].std((0, 1)) + 1e-6
    mean_t = target_features[train].mean(0)
    std_t = target_features[train].std(0) + 1e-6
    sequence_scaled = (sequence - mean_s) / std_s
    target_scaled = (target_features - mean_t) / std_t
    mode = config["target"]

    def fit(indices, epochs, y_mean, y_std):
        model = TransformerQuantile(
            sequence.shape[2], target_features.shape[1], sequence.shape[1],
            config["d_model"], config["heads"], config["layers"], config["dropout"]).to(DEVICE)
        optimizer = torch.optim.AdamW(model.parameters(), lr=config["lr"], weight_decay=1e-4)
        rng = np.random.default_rng(seed)
        batch = config["batch"]
        for _ in range(epochs):
            model.train()
            perm = rng.permutation(indices)
            for start in range(0, len(perm), batch):
                index = perm[start:start + batch]
                s = torch.as_tensor(sequence_scaled[index], device=DEVICE)
                t = torch.as_tensor(target_scaled[index], device=DEVICE)
                yb = torch.as_tensor(target_transform(y[index], mode, y_mean, y_std), device=DEVICE)
                output = model(s, t)
                p50, p90 = torch.sort(output, dim=1).values[:, 0], torch.sort(output, dim=1).values[:, 1]
                loss = pinball_tensor(p50, yb, 0.5) + pinball_tensor(p90, yb, 0.9)
                optimizer.zero_grad()
                loss.backward()
                torch.nn.utils.clip_grad_norm_(model.parameters(), 1.0)
                optimizer.step()
        return model

    y_train = y[train]
    y_mean = float(np.mean(np.log1p(y_train))) if mode == "log" else float(y_train.mean())
    y_std = float(np.std(np.log1p(y_train))) if mode == "log" else float(y_train.std())
    # Use a fixed epoch budget for the initial sweep; validation is checked
    # after training to keep this sweep affordable.
    initial = fit(train_idx, config["epochs"], y_mean, y_std)
    initial.eval()
    with torch.no_grad():
        output = initial(
            torch.as_tensor(sequence_scaled[val_idx], device=DEVICE),
            torch.as_tensor(target_scaled[val_idx], device=DEVICE))
        p50, p90 = torch.sort(output, dim=1).values[:, 0], torch.sort(output, dim=1).values[:, 1]
        p50_np = target_inverse(p50.cpu().numpy(), mode, y_mean, y_std)
        p90_np = target_inverse(p90.cpu().numpy(), mode, y_mean, y_std)
        validation_metrics = evaluate(y[val_idx], p50_np, p90_np, persistence[val_idx])
        validation_p50_np = p50_np.copy()
        validation_p90_np = p90_np.copy()
    y_full = y[full_train]
    if mode == "log":
        y_mean = float(np.mean(np.log1p(y_full)))
        y_std = float(np.std(np.log1p(y_full)))
    else:
        y_mean = float(y_full.mean())
        y_std = float(y_full.std())
    final = fit(full_idx, config["epochs"], y_mean, y_std)
    final.eval()
    with torch.no_grad():
        output = final(
            torch.as_tensor(sequence_scaled[test_idx], device=DEVICE),
            torch.as_tensor(target_scaled[test_idx], device=DEVICE))
        p50, p90 = torch.sort(output, dim=1).values[:, 0], torch.sort(output, dim=1).values[:, 1]
        p50_np = target_inverse(p50.cpu().numpy(), mode, y_mean, y_std)
        p90_np = target_inverse(p90.cpu().numpy(), mode, y_mean, y_std)
        test_metrics = evaluate(y[test_idx], p50_np, p90_np, persistence[test_idx])
    result = {"validation": validation_metrics, "test": test_metrics}
    if return_predictions:
        result["validation_y"] = y[val_idx].tolist()
        result["validation_p50"] = validation_p50_np.tolist()
        result["validation_p90"] = validation_p90_np.tolist()
        result["test_y"] = y[test_idx].tolist()
        result["test_p50"] = p50_np.tolist()
        result["test_p90"] = p90_np.tolist()
    return result


def main() -> None:
    data, masks = prepare()
    results = {}
    mlp_configs = [
        {"name": "mlp_64_32_raw", "hidden": [64, 32], "dropout": 0.1, "lr": 1e-3, "batch": 64,
         "epochs": 300, "patience": 25, "target": "raw"},
        {"name": "mlp_64_32_log", "hidden": [64, 32], "dropout": 0.1, "lr": 1e-3, "batch": 64,
         "epochs": 300, "patience": 25, "target": "log"},
        {"name": "mlp_128_64_raw", "hidden": [128, 64], "dropout": 0.15, "lr": 1e-3, "batch": 64,
         "epochs": 300, "patience": 25, "target": "raw"},
        {"name": "mlp_128_64_log", "hidden": [128, 64], "dropout": 0.15, "lr": 1e-3, "batch": 64,
         "epochs": 300, "patience": 25, "target": "log"},
    ]
    for config in mlp_configs:
        started = time.time()
        result = run_mlp(data, masks, config, seed=7)
        results[config["name"]] = result
        print("MLP", config["name"], result, f"{time.time() - started:.1f}s", flush=True)

    transformer_configs = [
        {"name": "transformer_t28_d32_raw", "d_model": 32, "heads": 4, "layers": 2,
         "dropout": 0.1, "lr": 1e-3, "batch": 64, "epochs": 120, "target": "raw"},
        {"name": "transformer_t28_d32_log", "d_model": 32, "heads": 4, "layers": 2,
         "dropout": 0.1, "lr": 1e-3, "batch": 64, "epochs": 120, "target": "log"},
        {"name": "transformer_t28_d64_raw", "d_model": 64, "heads": 4, "layers": 2,
         "dropout": 0.15, "lr": 1e-3, "batch": 64, "epochs": 120, "target": "raw"},
        {"name": "transformer_t28_d64_log", "d_model": 64, "heads": 4, "layers": 2,
         "dropout": 0.15, "lr": 1e-3, "batch": 64, "epochs": 120, "target": "log"},
    ]
    for config in transformer_configs:
        started = time.time()
        result = run_transformer(data, masks, config, seed=7)
        results[config["name"]] = result
        print("Transformer", config["name"], result, f"{time.time() - started:.1f}s", flush=True)

    (OUTPUT / "neural_metrics.json").write_text(json.dumps(results, indent=2) + "\n", encoding="utf-8")


if __name__ == "__main__":
    main()
