"""Seatwise 离线脚本入口。

第三周落地：数据质量六维闸门、B1–B3/D1–D2 训练与 ONNX 导出、固定时间切分回测。
"""

import argparse
from collections.abc import Callable

from seatwise import backtest as backtest_module
from seatwise import models, quality

Task = Callable[[], int]


def quality_task() -> int:
    report = quality.run()
    print(f"quality: {len(report['records'])} records (six dimensions x two datasets)")
    quality.print_report(report)
    return 0


def train_task() -> int:
    models.save_models()
    print("train: B3 + D2 trained; ONNX and contracts written to ml/models")
    print("B1/B2 use assumed ranges from config.py; see reports/backtest.md")
    return 0


def backtest_task() -> int:
    report = backtest_module.run()
    print(f"b3 gain={report['b3']['relative_gain'] * 100:.1f}% "
          f"d1 ratio={report['d1']['ratio']} "
          f"calibration={report['d2']['max_calibration_deviation'] * 100:.2f}pp "
          f"coverage={report['d2']['coverage'] * 100:.1f}%")
    print("gates:", report["gates"])
    print(f"report: ml/reports/backtest.md (passed={report['passed']})")
    return 0 if report["passed"] else 1


TASKS: dict[str, Task] = {
    "quality": quality_task,
    "train": train_task,
    "backtest": backtest_task,
}


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(prog="main.py", description="Seatwise 离线训练与数据脚本")
    parser.add_argument("--task", required=True, choices=sorted(TASKS), help="要执行的任务")
    args = parser.parse_args(argv)
    return TASKS[args.task]()


if __name__ == "__main__":
    raise SystemExit(main())
