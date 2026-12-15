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

`ml/artifacts/` tracks the active immutable release under `releases/<release-id>/`
(six ONNX files, `feature_contract.json`, `backtest.json`), the `CURRENT_RELEASE`
pointer, the contract template `feature_contract.json`, the latest evaluation
`backtest.json`, `quality.json`, and `b1_b2_assumptions.json`. Raw data is ignored;
artifacts are small and are used by the Java `PredictionParityTest` through the
`CURRENT_RELEASE` pointer.

The current active versions are the tuned candidates:

```text
b3-2026w51
d1-2026w51
d2-2026w51
```

The matching persistence comparison versions are:

```text
b3-2026w51-persistence
d1-2026w51-persistence
d2-2026w51-persistence
```

They have the same input heads and output shapes as the candidates. Persistence rows
carry `metrics.baseline=true` and are intended for version-switch acceptance, not for
release-gate comparison.

B1/B2 have no observed booking/check-in labels; their artifact is
`ASSUMPTION_ONLY`, not a trained model. Do not present it as measured behaviour.

## Final 2026w51 model export

The official `main.py` tasks now use the 2026w51 pipeline:

- `quality` runs the six data-quality gates;
- `train` trains in a temporary directory, evaluates all gates, and publishes the six
  candidate/persistence ONNX files, `feature_contract.json` and `backtest.json` only
  when every model passes; a failed gate leaves the old artifacts untouched;
- `backtest` trains in a temporary directory, evaluates the latest models, and writes
  `backtest.json` without overwriting production artifacts.

Training uses PyTorch 2.10 (CPU wheels are sufficient). The project `.venv` is the
official offline environment; the backend runtime does not import PyTorch and only
loads the exported ONNX artifacts. The frozen input/output contract and the
“replace ONNX without backend code” boundary are documented in
[docs/ONNX_CONTRACT.md](../docs/ONNX_CONTRACT.md).

D1 does not use B1 or B3 in this release. D2 consumes D1 P50/P90 and a 0.80
utilization proxy label; this is a proxy target, not measured find-seat success.
