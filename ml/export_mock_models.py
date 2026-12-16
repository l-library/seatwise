"""Export contract-conformant mock ONNX artifacts for B1..D3.

The mock files use the same named input heads and output heads as future trained
models. Missing observations can therefore be served through the same runtime path
and later replaced by changing only the artifact and model_version.
"""

from __future__ import annotations

import argparse
import json
import shutil
import tempfile
from pathlib import Path
from typing import Any

import torch

ROOT = Path(__file__).resolve().parent
ARTIFACTS = ROOT / "artifacts"
CONTRACT = ARTIFACTS / "feature_contract.json"


class ConstantModel(torch.nn.Module):
    """Return fixed tensors while keeping every declared input in the graph."""

    def __init__(self, output_specs: list[dict[str, Any]],
                 output_values: dict[str, list[float]]) -> None:
        super().__init__()
        self.output_specs = output_specs
        for index, spec in enumerate(output_specs):
            self.register_buffer(
                f"constant_{index}",
                torch.tensor(output_values[spec["name"]], dtype=torch.float32),
            )

    def forward(self, *inputs: torch.Tensor) -> tuple[torch.Tensor, ...] | torch.Tensor:
        batch = inputs[0].shape[0]
        zero = sum(value.sum() for value in inputs) * 0.0
        outputs = []
        for index, spec in enumerate(self.output_specs):
            shape = (batch, *spec["shape"])
            value = getattr(self, f"constant_{index}")
            outputs.append(value.reshape((1, *spec["shape"])).expand(shape) + zero)
        return outputs[0] if len(outputs) == 1 else tuple(outputs)


class WasteFormulaModel(torch.nn.Module):
    """B1/B2-driven mock for D3 expected wasted seat-minutes."""

    def forward(self, *inputs: torch.Tensor) -> torch.Tensor:
        (_, _, no_show, seat_context, _, _, _, _) = inputs
        batch = inputs[0].shape[0]
        p_show = no_show[:, 0]
        p_no_show = no_show[:, 1]
        mean_stay = inputs[1][:, 0]
        booked_seats = seat_context[:, 1]
        booked_minutes = seat_context[:, 2]
        waste = booked_seats * (
            p_no_show * booked_minutes
            + p_show * torch.relu(booked_minutes - mean_stay)
        )
        zero = sum(value.sum() for value in inputs) * 0.0
        return waste.reshape(batch, 1) + zero


def _output_specs(section: dict[str, Any]) -> list[dict[str, Any]]:
    return section.get("outputs") or [section["output"]]


def _mock_values(section: dict[str, Any]) -> dict[str, list[float]]:
    if "mock_outputs" in section:
        return section["mock_outputs"]
    return {_output_specs(section)[0]["name"]: section["mock_output"]}


def _export(path: Path, section: dict[str, Any], model: torch.nn.Module) -> None:
    inputs = tuple(
        torch.zeros(1, *head["shape"], dtype=torch.float32)
        for head in section["input_heads"]
    )
    input_names = [head["name"] for head in section["input_heads"]]
    output_names = [spec["name"] for spec in _output_specs(section)]
    dynamic_axes = {name: {0: "batch"} for name in input_names + output_names}
    path.parent.mkdir(parents=True, exist_ok=True)
    torch.onnx.export(
        model,
        inputs,
        path,
        input_names=input_names,
        output_names=output_names,
        opset_version=17,
        dynamo=False,
        dynamic_axes=dynamic_axes,
    )


def export_mocks(artifacts: Path) -> list[Path]:
    contract = json.loads(CONTRACT.read_text(encoding="utf-8"))
    exported = []
    for family in ("B1", "B2", "B3", "D1", "D2", "D3"):
        section = contract[family]
        artifact = artifacts / section["mock_artifact"]
        if section.get("mock_kind") == "waste_formula":
            model: torch.nn.Module = WasteFormulaModel().eval()
        else:
            model = ConstantModel(_output_specs(section), _mock_values(section)).eval()
        _export(artifact, section, model)
        exported.append(artifact)
    return exported


def publish_mock_release(artifacts: Path) -> Path:
    """Keep current artifacts and add all six mock files in a new immutable release."""
    from final_pipeline import _publish, current_release

    current = current_release(artifacts)
    source = current if current is not None else artifacts
    staging = Path(tempfile.mkdtemp(prefix="seatwise-mock-release-"))
    try:
        for file in source.iterdir():
            if file.is_file() and file.name != "CURRENT_RELEASE":
                shutil.copy2(file, staging / file.name)
        shutil.copy2(CONTRACT, staging / "feature_contract.json")
        for file in export_mocks(staging):
            pass
        names = tuple(sorted(file.name for file in staging.iterdir() if file.is_file()))
        _publish(staging, artifacts, names)
        return current_release(artifacts) or artifacts
    finally:
        shutil.rmtree(staging, ignore_errors=True)


def main() -> None:
    parser = argparse.ArgumentParser()
    parser.add_argument("--publish", action="store_true",
                        help="publish a new release containing current and mock artifacts")
    args = parser.parse_args()
    exported = export_mocks(ARTIFACTS)
    for path in exported:
        print(path.relative_to(ROOT))
    if args.publish:
        print(publish_mock_release(ARTIFACTS).relative_to(ROOT))


if __name__ == "__main__":
    main()
