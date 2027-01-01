"""Train and export the seven-day occupancy Transformer and frozen v2 probability head."""
from argparse import ArgumentParser
from pathlib import Path

import numpy as np
import onnx
import torch
from onnx import TensorProto, compose, helper, shape_inference
from torch import nn

import weekly_forecast as weekly

WIDTH = 64
SEEDS = (7, 19, 43)
EPOCHS = 65
PATIENCE = 10
BATCH = 48
ARTIFACT = "zone-forecast-7d-v3.onnx"
METRICS = "weekly_transformer_metrics.json"


def history_tensor(history, expected):
    observed = np.isfinite(history)
    return np.stack([np.where(observed, history, 0), observed, expected], axis=-1).astype(np.float32)


class HourlyTransformer(nn.Module):
    def __init__(self, target_size):
        super().__init__()
        self.history_projection = nn.Linear(24 * 3, WIDTH)
        self.history_positions = nn.Parameter(torch.randn(1, 28, WIDTH) * .02)
        self.encoder = nn.TransformerEncoder(
            nn.TransformerEncoderLayer(WIDTH, 4, WIDTH * 2, dropout=.15,
                                       norm_first=True, batch_first=True),
            num_layers=2,
        )
        self.target_projection = nn.Linear(target_size, WIDTH)
        self.cross_attention = nn.MultiheadAttention(WIDTH, 4, dropout=.10, batch_first=True)
        self.head = nn.Sequential(
            nn.LayerNorm(WIDTH * 2), nn.Linear(WIDTH * 2, WIDTH),
            nn.ReLU(), nn.Dropout(.10), nn.Linear(WIDTH, 2),
        )
        nn.init.zeros_(self.head[-1].weight)
        with torch.no_grad():
            self.head[-1].bias.copy_(torch.tensor([0., -2.2]))

    def forward(self, history, targets, baseline):
        tokens = self.history_projection(history.flatten(2)) + self.history_positions
        encoded = self.encoder(tokens)
        queries = self.target_projection(targets)
        context = self.cross_attention(queries, encoded, encoded, need_weights=False)[0]
        values = self.head(torch.cat([queries, context], dim=-1))
        p50 = (baseline + values[..., 0]).clamp(0, 1)
        p90 = p50 + (1 - p50) * values[..., 1].sigmoid()
        return torch.stack([p50, p90], dim=-1)


def pinball(prediction, y, mask):
    error = y.unsqueeze(-1) - prediction
    quantile = prediction.new_tensor([.5, .9])
    return torch.maximum(quantile * error, (quantile - 1) * error)[mask].mean()


def fit(data, device):
    torch.set_num_threads(2)
    train_ids = np.flatnonzero(data["train"])
    val_ids = np.flatnonzero(data["calibration"])
    target_features = data["future"]
    normalization = target_features[train_ids].reshape(-1, target_features.shape[-1])
    mean = normalization.mean(axis=0, dtype=np.float64).astype(np.float32)
    scale = normalization.std(axis=0, dtype=np.float64).astype(np.float32).clip(1e-6)
    features = torch.from_numpy((target_features - mean) / scale).to(device)
    history = torch.from_numpy(data["history"]).to(device)
    baseline = torch.from_numpy(target_features[..., 2].copy()).to(device)
    mask = torch.from_numpy(np.isfinite(data["labels"])).to(device)
    y = torch.from_numpy(np.nan_to_num(data["labels"], nan=0.0)).to(device)
    val_idx = torch.as_tensor(val_ids, device=device)
    candidates = []
    for seed in SEEDS:
        torch.manual_seed(seed)
        rng = np.random.default_rng(seed)
        model = HourlyTransformer(features.shape[-1]).to(device)
        optimizer = torch.optim.AdamW(model.parameters(), lr=.001, weight_decay=.0001)
        best = float("inf")
        for epoch in range(1, EPOCHS + 1):
            model.train()
            for ids in np.array_split(rng.permutation(train_ids), int(np.ceil(len(train_ids) / BATCH))):
                ix = torch.as_tensor(ids, device=device)
                optimizer.zero_grad(set_to_none=True)
                pred = model(history[ix], features[ix], baseline[ix])
                loss = pinball(pred, y[ix], mask[ix])
                loss.backward()
                nn.utils.clip_grad_norm_(model.parameters(), 1.0)
                optimizer.step()
            model.eval()
            with torch.no_grad():
                pred = model(history[val_idx], features[val_idx], baseline[val_idx])
                val_mae = (pred[..., 0] - y[val_idx]).abs()[mask[val_idx]].mean().item()
            if val_mae < best - 1e-5:
                best, best_epoch = val_mae, epoch
                weights = {k: v.detach().cpu().clone() for k, v in model.state_dict().items()}
            if epoch == 1 or epoch % 10 == 0:
                print(f"seed={seed} epoch={epoch} val_mae={val_mae:.6f} best={best:.6f}", flush=True)
            if epoch - best_epoch >= PATIENCE:
                break
        candidates.append({"seed": seed, "epoch": best_epoch, "val_mae": best, "weights": weights})
        print(f"seed={seed} stopped={epoch} selected_epoch={best_epoch} val_mae={best:.6f}", flush=True)

    # Select the checkpoint on validation MAE before evaluating the held-out period.
    choice = min(candidates, key=lambda entry: entry["val_mae"])
    return {**choice, "context_mean": mean, "context_scale": scale}


class WeeklyOutput(nn.Module):
    def __init__(self, model, mean, scale):
        super().__init__()
        self.model = model
        self.register_buffer("mean", torch.as_tensor(mean))
        self.register_buffer("scale", torch.as_tensor(scale))

    def forward(self, history, features):
        return self.model(history, (features - self.mean) / self.scale, features[..., 2])


def windows(data_dir):
    by_window = {}

    def collect(origin, zone, history, expected, features, target):
        by_window[origin.to_datetime64(), zone] = (history_tensor(history, expected), features, target)

    raw = weekly.dataset(data_dir, on_window=collect)
    keys = sorted(by_window)
    histories, features, labels = zip(*(by_window[key] for key in keys))
    origins = np.asarray([origin for origin, _ in keys], dtype="datetime64[ns]")
    validation_start = np.datetime64(raw["validation_start"])
    test_start = np.datetime64(raw["test_start"])
    return {
        "history": np.asarray(histories, dtype=np.float32),
        "future": np.asarray(features, dtype=np.float32),
        "labels": np.asarray(labels, dtype=np.float32),
        "train": origins < validation_start,
        "calibration": (origins >= validation_start) & (origins < test_start),
        "test": origins >= test_start,
    }


def export(state, probability_source, destination):
    model = HourlyTransformer(len(state["context_mean"]))
    model.load_state_dict(state["weights"])
    wrapper = WeeklyOutput(model, state["context_mean"], state["context_scale"]).eval()
    torch.backends.mha.set_fastpath_enabled(False)
    occupancy_file = destination.with_suffix(".occupancy.tmp")
    try:
        torch.onnx.export(
            wrapper, (torch.zeros(2, 28, 24, 3), torch.zeros(2, 168, len(state["context_mean"]))),
            str(occupancy_file), opset_version=17, dynamo=False,
            input_names=["history", "features"], output_names=["occupancy"],
            dynamic_axes={name: {0: "batch"} for name in ("history", "features", "occupancy")},
        )
        occupancy = onnx.load(occupancy_file)
    finally:
        occupancy_file.unlink(missing_ok=True)
    probability = shape_inference.infer_shapes(onnx.load(probability_source))
    head = onnx.utils.Extractor(probability).extract_model(["features"], ["probability"])
    graph = compose.add_prefix(head, "v2_").graph
    nodes = [
        *occupancy.graph.node,
        helper.make_node("Identity", ["features"], ["v2_features"]),
        *graph.node,
        helper.make_node("Reshape", ["v2_probability", "probability_shape"], ["weekly_probability"]),
        helper.make_node("Concat", ["occupancy", "weekly_probability"], ["forecast"], axis=2),
    ]
    result = helper.make_model(
        helper.make_graph(
            nodes, "weekly_transformer", list(occupancy.graph.input),
            [helper.make_tensor_value_info("forecast", TensorProto.FLOAT, ["batch", 168, 3])],
            initializer=[
                *occupancy.graph.initializer, *graph.initializer,
                helper.make_tensor("probability_shape", TensorProto.INT64, [3], [-1, 168, 1]),
            ],
        ),
        ir_version=9,
        opset_imports=[helper.make_opsetid("", 17), helper.make_opsetid("ai.onnx.ml", 1)],
    )
    onnx.checker.check_model(result)
    onnx.save(result, destination)
    return wrapper


def main():
    parser = ArgumentParser(description=__doc__)
    parser.add_argument("--data-dir", type=Path, default=weekly.ROOT / "data")
    parser.add_argument("--v2", type=Path, required=True, help="Frozen v2 ONNX supplying find-seat probability")
    parser.add_argument("--output", type=Path, required=True)
    parser.add_argument("--checkpoint", type=Path, help="Export an existing trusted PyTorch checkpoint")
    args = parser.parse_args()
    if args.checkpoint:
        # Only load a trusted local checkpoint. The original run stored NumPy normalization arrays.
        state = torch.load(args.checkpoint, map_location="cpu", weights_only=False)
    else:
        device = torch.device("cuda" if torch.cuda.is_available() else "cpu")
        state = fit(windows(args.data_dir), device)
    export(state, args.v2, args.output)


if __name__ == "__main__":
    main()
