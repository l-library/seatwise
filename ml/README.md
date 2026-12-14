# ml — week-3 offline pipeline

All third-week data references start from `ml/data`:

```
ml/data/
├── dataverse_files/   # HKUST daily WiFi CSVs (raw, not committed)
├── kth/               # KTH occupancy parquet (raw, not committed)
└── external/          # external factors (committed)
    ├── hkust_calendar_terms.json
    ├── kth_term_calendar.json   # approximate, labelled
    ├── b1_b2_assumptions.json
    └── manifest.json
```

## Commands

```bash
cd ml
uv sync
uv run python main.py --task quality    # 6 quality gates -> artifacts/quality.json
uv run python main.py --task backtest   # fixed-time backtest -> artifacts/backtest.json
uv run python main.py --task train      # passing gates -> ONNX + feature_contract.json
uv run pytest -q
```

Defaults: `--data-dir ml/data`, `--output-dir ml/artifacts`.

## Raw data and CI

CI runs `pytest` only. Raw HKUST/KTH data is not committed and is not available
in the cloud: quality/backtest/train require the reviewer/operator to place the
two raw datasets under `ml/data/dataverse_files/` and `ml/data/kth/`. The PR
description must say this explicitly; `ml/data/external/` and the exported
artifacts are committed.

## External factors

- HKUST term/exam/break and week-of-term from the parsed academic calendar.
- Approximate KTH term calendar for 2024-2027 (labelled approximate; KTH exam
  periods are not modelled, `exam` is HKUST-only).
- Public holidays, timetable, weather and campus events are **not** integrated;
  `manifest.json` lists them as missing and the report carries `external.missing`.

G3 coverage is computed as the fraction of zone × 30-minute slots with external
calendar coverage and a valid freshness window (`valid_until`), not from KTH
sampling completeness. Current measured coverage is ~96.5%.

## Artifacts

Tracked files in `ml/artifacts/`: `b3-demand.onnx`, `d1-occupancy.onnx`,
`d2-find-seat.onnx`, `d2-find-seat-test.onnx`, `feature_contract.json`, `quality.json`,
`backtest.json`, `b1_b2_assumptions.json`. Raw data is ignored; artifacts are small and
are used by the Java `PredictionParityTest`.

The current active versions are **link-through test versions**:

```text
b3-2026w50-test
d1-2026w50-test
d2-2026w50-test
```

They are not final tuned models. Future tuning adds a new ONNX file and a new
`model_version` row; the runtime contract does not change.

B1/B2 have no observed booking/check-in labels; their artifact is
`ASSUMPTION_ONLY`, not a trained model. Do not present it as measured behaviour.
