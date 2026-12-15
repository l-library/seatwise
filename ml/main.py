"""Seatwise offline data-quality, training, and backtest commands."""

import argparse
from collections.abc import Callable
from pathlib import Path
import sys

from final_pipeline import run_final_backtest
from pipeline import PipelineInputError, run_quality

Task = Callable[[Path, Path], int]


def quality(data_dir: Path, output_dir: Path) -> int:
    report = run_quality(data_dir, output_dir)
    print(f"quality: {report['passed']}/{report['total']} gates passed; report: {output_dir / 'quality.json'}")
    return 0 if report["passed"] == report["total"] else 1


def train(data_dir: Path, output_dir: Path) -> int:
    report = run_final_backtest(data_dir, output_dir, export=True)
    print(f"train: {report['candidate_artifacts']} candidate artifacts; "
          f"report: {output_dir / 'backtest.json'}")
    return 0 if report["evaluated_models"] and (
        report["passed_models"] == report["evaluated_models"]) else 1


def backtest(data_dir: Path, output_dir: Path) -> int:
    report = run_final_backtest(data_dir, output_dir, export=False)
    print(f"backtest: {report['passed_models']}/{report['evaluated_models']} model gates passed; "
          f"report: {output_dir / 'backtest.json'}")
    return 0 if report["passed_models"] == report["evaluated_models"] and report["evaluated_models"] else 1


TASKS: dict[str, Task] = {
    "quality": quality,
    "train": train,
    "backtest": backtest,
}


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(prog="main.py", description="Seatwise 离线训练与数据脚本")
    parser.add_argument("--task", required=True, choices=sorted(TASKS), help="要执行的任务")
    parser.add_argument(
        "--data-dir",
        type=Path,
        default=Path(__file__).resolve().parent / "data",
        help="数据根目录，默认 ml/data（dataverse_files/、kth/、external/）",
    )
    parser.add_argument(
        "--output-dir",
        type=Path,
        default=Path(__file__).resolve().parent / "artifacts",
        help="质量报告、回测报告和通过闸门的 ONNX 工件目录",
    )
    args = parser.parse_args(argv)
    try:
        return TASKS[args.task](args.data_dir, args.output_dir)
    except PipelineInputError as exc:
        print(f"error: {exc}", file=sys.stderr)
        return 2


if __name__ == "__main__":
    raise SystemExit(main())
