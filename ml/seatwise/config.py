"""Shared paths and assumptions for the Seatwise offline pipeline."""

from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
DATA_DIR = ROOT / "ml" / "data"
HKUST_DIR = DATA_DIR / "dataverse_files"
KTH_FILE = DATA_DIR / "kth" / "train-00000-of-00001.parquet"
CALENDAR_FILE = ROOT / "docs" / "evidence" / "hkust_calendar_terms.json"
MODEL_DIR = ROOT / "ml" / "models"
REPORT_DIR = ROOT / "ml" / "reports"

MODEL_VERSION = "d2-2026w50"
B3_VERSION = "b3-2026w50"

# B1/B2 没有真实预约与签到标签：只用假设区间，报告与接口必须注明（PLAN 第三周）。
B1_STAY_MINUTES = (45, 120)
B2_NO_SHOW_RATE = (0.08, 0.16)
PROXY_NOTE = "WiFi/门禁推断值，仅作代理指标，不是真实占座观测（R12）"

# 固定时间切分（不随机），回测窗口与 docs/evidence 的 baseline 对齐。
B3_FIT_END = "2018-08-31"
B3_HOLDOUT = ("2018-09-01", "2019-06-30")
D2_TRAIN_RATIO = 0.70
D2_VALID_RATIO = 0.85
D2_EVENT_UTIL = 0.50
D2_DAY_START = 7
D2_DAY_END = 23
# June-July are summer closure/low season: keep the term window so calibration is
# measured on comparable weeks instead of a month the library is nearly empty.
D2_DATA_END = "2025-05-31"
