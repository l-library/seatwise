"""Seed sweep for the strongest B3 neural candidates."""

from __future__ import annotations

import json
import sys
import time
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
if str(ROOT) not in sys.path:
    sys.path.insert(0, str(ROOT))

from b3_quantile_torch import prepare, run_mlp, run_transformer

OUTPUT = ROOT / "artifacts" / "b3-experiments"
RESULTS: dict[str, list[dict]] = {}


def record(name: str, seed: int, result: dict) -> None:
    result = {"seed": seed, **result}
    RESULTS.setdefault(name, []).append(result)
    print(name, seed, result, flush=True)


def main() -> None:
    data, masks = prepare()
    configs = [
        ("mlp_128_64_raw", run_mlp, {
            "hidden": [128, 64], "dropout": 0.15, "lr": 1e-3, "batch": 64,
            "epochs": 300, "patience": 25, "target": "raw"}),
        ("transformer_d32_raw", run_transformer, {
            "d_model": 32, "heads": 4, "layers": 2, "dropout": 0.1, "lr": 1e-3,
            "batch": 64, "epochs": 120, "target": "raw"}),
        ("transformer_d64_raw", run_transformer, {
            "d_model": 64, "heads": 4, "layers": 2, "dropout": 0.15, "lr": 1e-3,
            "batch": 64, "epochs": 120, "target": "raw"}),
    ]
    for seed in (1, 2):
        for name, runner, config in configs:
            started = time.time()
            result = runner(data, masks, config, seed=seed)
            record(name, seed, {**result, "seconds": round(time.time() - started, 1)})
    (OUTPUT / "neural_seed_sweep.json").write_text(
        json.dumps(RESULTS, indent=2) + "\n", encoding="utf-8")


if __name__ == "__main__":
    main()
