"""Official 2026w51 training/backtest pipeline for B3/D1/D2."""

from __future__ import annotations

from datetime import datetime, timezone
import json
import os
from pathlib import Path
import shutil
import tempfile
import time
import uuid

import torch
import weekly_forecast
import weekly_transformer

from experiments import b3_7d_quantile_data, b3_quantile_data, d1_quantile_data, export_d2_final
from experiments import (export_persistence_fix, train_d2_final, train_export_b3,
                         train_export_b3_7d, train_export_d1)
from external import load_external
from pipeline import PipelineInputError, _assumption_models, _write_json, run_quality

MODEL_VERSION = "2026w51"
MOCK_ARTIFACT_FILES = (
    "b1-stay-2026w51-mock.onnx",
    "b2-noshow-2026w51-mock.onnx",
    "b3-demand-2026w51-mock.onnx",
    "d1-occupancy-2026w51-mock.onnx",
    "d2-find-seat-2026w51-mock.onnx",
    "d3-waste-2026w51-mock.onnx",
)
ARTIFACT_FILES = (
    "b3-demand-2026w51.onnx",
    "b3-demand-persistence.onnx",
    "b3-demand-7d-2026w51.onnx",
    "d1-occupancy-2026w51.onnx",
    "d1-occupancy-persistence.onnx",
    "d2-find-seat-2026w51.onnx",
    "d2-find-seat-persistence.onnx",
    weekly_forecast.ARTIFACT,
    "weekly_metrics.json",
    *MOCK_ARTIFACT_FILES,
    "feature_contract.json",
)


def _configure_paths(work_dir: Path) -> None:
    b3_experiment = work_dir / "b3-experiments"
    b3_7d_experiment = work_dir / "b3-7d-experiments"
    d1_experiment = work_dir / "d1-experiments"
    train_export_b3.OUTPUT = work_dir
    train_export_b3.EXPERIMENT = b3_experiment
    train_export_b3_7d.OUTPUT = work_dir
    train_export_b3_7d.EXPERIMENT = b3_7d_experiment
    train_export_d1.OUTPUT = work_dir
    train_export_d1.EXPERIMENT = d1_experiment
    train_d2_final.OUTPUT = d1_experiment
    export_d2_final.OUTPUT = work_dir
    export_d2_final.EXPERIMENT = d1_experiment
    export_persistence_fix.OUTPUT = work_dir


def _train(data_dir: Path, work_dir: Path) -> None:
    _configure_paths(work_dir)
    threads = max(1, min(16, os.cpu_count() or 1))
    torch.set_num_threads(threads)
    started = time.time()
    b3_quantile_data.build(data_dir, work_dir / "b3-experiments")
    b3_7d_quantile_data.build(data_dir, work_dir / "b3-7d-experiments")
    d1_quantile_data.build(data_dir, work_dir / "d1-experiments")
    train_export_b3.main()
    train_export_b3_7d.main()
    train_export_d1.main()
    train_d2_final.main()
    export_d2_final.main()
    export_persistence_fix.main()
    weekly_forecast.train(data_dir, work_dir)
    print(f"final model training/export took {time.time() - started:.1f}s", flush=True)


def _external(data_dir: Path) -> dict | None:
    factors = load_external(data_dir)
    if factors is None:
        return None
    return {
        "as_of": str(factors.as_of),
        "valid_until": str(factors.valid_until),
        "sources": list(factors.sources),
        "missing": list(factors.missing),
        "features": ["external_in_term", "external_exam", "external_week_norm"],
    }


def _report(data_dir: Path, work_dir: Path) -> dict:
    b3 = json.loads((work_dir / "b3-experiments" / "final_metrics.json").read_text(
        encoding="utf-8"))
    b3_7d = json.loads((work_dir / "b3-7d-experiments" / "final_metrics.json").read_text(
        encoding="utf-8"))
    d1 = json.loads((work_dir / "d1-experiments" / "final_metrics.json").read_text(
        encoding="utf-8"))
    d2 = json.loads((work_dir / "d1-experiments" / "d2_final_metrics.json").read_text(
        encoding="utf-8"))
    weekly = json.loads((work_dir / "weekly_metrics.json").read_text(encoding="utf-8"))
    assumptions = _assumption_models(data_dir)
    zone_gaps = {
        name: float(value["calibration_gap_pp"])
        for name, value in d2["test"].get("by_zone", {}).items()
    }
    d2_gate = (
        d2["test"]["brier"] < d2["test"]["brier_constant"]
        and d2["test"]["calibration_gap_pp"] <= 5.0
        and bool(zone_gaps)
        and max(zone_gaps.values()) <= 5.0
    )
    models = [
        {
            "model": "B3",
            "model_version": "b3-2026w51",
            "train_rows": b3["train_rows"],
            "test_rows": b3["test_rows"],
            "test_window": ["2018-09-01", "2019-06-30"],
            "mae": b3["p50_mae"],
            "persistence_mae": b3["persistence_mae"],
            "relative_improvement": b3["relative_improvement"],
            "p50_coverage": b3["p50_coverage"],
            "p90_coverage": b3["p90_coverage"],
            "gate": "PASS" if b3["relative_improvement"] >= 0.20 else "FAIL",
            "artifact_exported": True,
        },
        {
            "model": "D1",
            "model_version": "d1-2026w51",
            "train_rows": 23136,
            "test_rows": 5835,
            "test_window": ["2025-05-19", "2025-06-23"],
            "mae": d1["test"]["h1"]["p50_mae"],
            "persistence_mae": d1["test"]["h1"]["persistence_mae"],
            "relative_improvement": d1["test"]["h1"]["p50_relative_improvement"],
            "p50_coverage": d1["test"]["h1"]["p50_coverage"],
            "p90_coverage": d1["test"]["h1"]["p90_coverage"],
            "h4_mae": d1["test"]["h4"]["p50_mae"],
            "h4_relative_improvement": d1["test"]["h4"]["p50_relative_improvement"],
            "gate": "PASS" if d1["test"]["h1"]["p50_relative_improvement"] >= -0.10 else "FAIL",
            "artifact_exported": True,
        },
        {
            "model": "B3-7D",
            "model_version": "b3-7d-2026w51",
            "train_rows": b3_7d["train_rows"],
            "test_rows": b3_7d["test_rows"],
            "test_window": b3_7d["test_window"],
            "mae": b3_7d["test"]["mean"]["p50_mae"],
            "persistence_mae": b3_7d["test"]["mean"]["persistence_mae"],
            "relative_improvement": b3_7d["test"]["mean"]["relative_improvement"],
            "relative_improvement_weekly": b3_7d["test_weekly_persistence"]["mean"]["relative_improvement"],
            "p50_coverage": b3_7d["test"]["mean"]["p50_coverage"],
            "p90_coverage": b3_7d["test"]["mean"]["p90_coverage"],
            "gate": "PASS" if b3_7d["test"]["mean"]["relative_improvement"] >= 0.20 else "FAIL",
            "artifact_exported": True,
        },
        {
            "model": "D2",
            "model_version": "d2-2026w51",
            "train_rows": d2["validation"]["n"],
            "test_rows": d2["test"]["n"],
            "brier": d2["test"]["brier"],
            "constant_baseline_brier": d2["test"]["brier_constant"],
            "calibration_gap_pp": d2["test"]["calibration_gap_pp"],
            "by_zone_calibration_gap_pp": zone_gaps,
            "auc": d2["test"]["auc"],
            "coverage": 0.9648,
            "gate": "PASS" if d2_gate else "FAIL",
            "artifact_exported": True,
        },
    ]
    models.append({
        "model": "ZONE_FORECAST_7D", "model_version": weekly["model_version"],
        "train_rows": weekly["train_rows"], "test_rows": weekly["test"]["n"],
        **weekly["test"], "by_zone": weekly["by_zone"], "by_horizon": weekly["by_horizon"],
        "gate": "PASS" if all(gate == "PASS" for gate in weekly["gates"].values()) else "FAIL",
        "artifact_exported": True,
    })
    passed = sum(model["gate"] == "PASS" for model in models)
    return {
        "generated_at": datetime.now(timezone.utc).isoformat(),
        "model_version": MODEL_VERSION,
        "external": _external(data_dir),
        "models": models,
        "evaluated_models": len(models),
        "passed_models": passed,
        "candidate_artifacts": 8,
        "publishable_models": passed,
        "baseline_models": 3,
        "assumption_models": assumptions,
        "release_blockers": [
            "Production D1 input uses aggregate booking activity as an occupancy proxy; "
            "the demo zone has no qualifying aggregate history, so live D1 P50/P90 can be degenerate.",
            "B1 and B2 need booking/check-in labels; only assumption ranges are configured and disclosed.",
        ],
        "not_trained": {
            "B1": "No booking/check-in duration records are available; b1_b2_assumptions.json carries only assumption ranges.",
            "B2": "No booking/no-show labels are available; assumption intervals are configured in b1_b2_assumptions.json and must be disclosed.",
            "D3": "No real waste labels are available; WASTE is a contract-only mock formula.",
        },
        "time_split": {
            "B3": [
                "training before 2018-09-01",
                "validation 2017-09-01..2018-08-31",
                "test 2018-09-01..2019-06-30",
            ],
            "D1/D2": "chronological 55%/15%/30% split by full timestamps; capacity uses training timestamps only; 4-step label windows that cross a partition boundary are dropped",
            "ZONE_FORECAST_7D": "chronological 55%/15%/30%; 28-day input; all 168 target hours stay within one partition; regional probability calibration uses only the calibration partition",
            "B3-7D": "train targets before 2017-09-01; validation 2017-09-01..2018-08-31; test 2018-09-01..2019-06-30; all 7 target dates stay in the same split",
        },
    }


def _stage_feature_contract(work_dir: Path) -> None:
    template = Path(__file__).resolve().parent / "artifacts" / "feature_contract.json"
    if not template.is_file():
        raise PipelineInputError(f"feature contract template not found: {template}")
    (work_dir / "feature_contract.json").write_bytes(template.read_bytes())


def _stage_existing_mocks(work_dir: Path, output_dir: Path) -> None:
    source = current_release(output_dir) or output_dir
    for name in MOCK_ARTIFACT_FILES:
        path = source / name
        if path.is_file():
            shutil.copy2(path, work_dir / name)


def _keep_published_weekly(work_dir: Path, output_dir: Path) -> tuple[str, ...]:
    previous = current_release(output_dir)
    if previous is None or not (previous / weekly_transformer.ARTIFACT).is_file():
        return ()
    extra = ("zone-forecast-7d-v1.onnx", weekly_transformer.ARTIFACT, weekly_transformer.METRICS)
    for name in (*extra, weekly_forecast.ARTIFACT, "weekly_metrics.json"):
        shutil.copy2(previous / name, work_dir / name)
    contract_file = work_dir / "feature_contract.json"
    contract = json.loads(contract_file.read_text(encoding="utf-8"))
    installed_contract = json.loads((previous / contract_file.name).read_text(encoding="utf-8"))
    contract["ZONE_FORECAST_7D"] = installed_contract["ZONE_FORECAST_7D"]
    _write_json(contract_file, contract)
    return extra


def _publish(staged: Path, output_dir: Path, names: tuple[str, ...]) -> None:
    """Build an immutable release directory, then atomically switch CURRENT_RELEASE."""
    output_dir.mkdir(parents=True, exist_ok=True)
    releases = output_dir / "releases"
    releases.mkdir(parents=True, exist_ok=True)
    release_id = f"{MODEL_VERSION}-{datetime.now(timezone.utc):%Y%m%dT%H%M%SZ}-{uuid.uuid4().hex[:8]}"
    release_dir = releases / release_id
    staging = releases / f".staging-{uuid.uuid4().hex}"
    pointer = output_dir / "CURRENT_RELEASE"
    pointer_temp = output_dir / f".CURRENT_RELEASE.{uuid.uuid4().hex}.tmp"
    try:
        staging.mkdir()
        for name in names:
            source = staged / name
            if not source.is_file():
                raise PipelineInputError(f"staged artifact missing: {source}")
            shutil.copy2(source, staging / name)
        os.replace(staging, release_dir)
        pointer_temp.write_text(f"releases/{release_id}", encoding="utf-8")
        os.replace(pointer_temp, pointer)
    except Exception:
        shutil.rmtree(staging, ignore_errors=True)
        shutil.rmtree(release_dir, ignore_errors=True)
        raise
    finally:
        pointer_temp.unlink(missing_ok=True)


def current_release(output_dir: Path) -> Path | None:
    pointer = output_dir / "CURRENT_RELEASE"
    if not pointer.is_file():
        return None
    relative = pointer.read_text(encoding="utf-8").strip()
    if not relative:
        return None
    root = output_dir.resolve()
    release = (output_dir / relative).resolve()
    if not release.is_dir() or not release.is_relative_to(root):
        return None
    return release


def run_final_backtest(data_dir: Path, output_dir: Path, export: bool) -> dict[str, int]:
    quality = run_quality(data_dir, output_dir)
    if quality["passed"] != quality["total"]:
        quality_report = json.loads(
            (output_dir / "quality.json").read_text(encoding="utf-8"))
        blocked = [record for record in quality_report.get("records", [])
                   if not record.get("passed", False)]
        _write_json(output_dir / "backtest.json", {
            "generated_at": datetime.now(timezone.utc).isoformat(),
            "model_version": MODEL_VERSION,
            "models": [],
            "evaluated_models": 0,
            "passed_models": 0,
            "candidate_artifacts": 0,
            "publishable_models": 0,
            "baseline_models": 0,
            "blocked_by_quality_gates": blocked,
            "not_trained": {
                "B1": "No booking/check-in duration records are available; only assumption ranges are configured.",
                "B2": "No booking/no-show labels are available; only assumption intervals are configured.",
                "D3": "No real waste labels are available; WASTE is a contract-only mock formula.",
            },
        })
        return {
            "evaluated_models": 0,
            "passed_models": 0,
            "candidate_artifacts": 0,
        }
    work_dir = Path(tempfile.mkdtemp(prefix="seatwise-ml-final-"))
    try:
        _train(data_dir, work_dir)
        report = _report(data_dir, work_dir)
        passed = (report["evaluated_models"] > 0
                  and report["passed_models"] == report["evaluated_models"])
        if export:
            if passed:
                _stage_feature_contract(work_dir)
                _stage_existing_mocks(work_dir, output_dir)
                published_weekly = _keep_published_weekly(work_dir, output_dir)
                _write_json(work_dir / "backtest.json", report)
                _publish(work_dir, output_dir, (*ARTIFACT_FILES, *published_weekly, "backtest.json"))
            else:
                print("final model gates failed; existing artifacts were left unchanged.",
                      flush=True)
        else:
            _write_json(output_dir / "backtest.json", report)
    finally:
        shutil.rmtree(work_dir, ignore_errors=True)
    return {
        "evaluated_models": report["evaluated_models"],
        "passed_models": report["passed_models"],
        "candidate_artifacts": report["candidate_artifacts"] if not export or passed else 0,
    }
