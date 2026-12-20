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
uv run python export_mock_models.py     # regenerate B1/B2/B3/D1/D2/D3 mock ONNX
uv run python export_mock_models.py --publish   # add all six mocks to a new release
uv run python weekly_forecast.py        # train/evaluate ZONE_FORECAST_7D (data in ml/data/)
uv run python weekly_forecast.py --publish  # add the weekly model to a new release
uv run python kth_grace_simulation.py   # offline KTH 30->60 demo simulation report
uv run python experiments/b3_7d_quantile_data.py   # B3-7D 7-day ratio dataset
uv run python experiments/train_export_b3_7d.py   # B3-7D ONNX + metrics
uv run pytest -q
```

Defaults: `--data-dir ml/data`, `--output-dir ml/artifacts`.

## Weekly zone forecast

The long-horizon API calls `zone-forecast-7d-v2.onnx` once. The model takes
`features [batch,168,24]` (`hourly_7d_v1`) and returns `forecast [batch,168,3]`
with hourly `p50`, `p90` and `find_seat_probability`. It replaces the old
B3-7D daily-ratio chain; the legacy artifact remains for offline comparison only.

Occupancy uses the historical weekday/hour mean plus a learned quantile
residual, so a zero correction retains the hourly pattern. The probability
classifier and calibration are unchanged.

`python scripts/demo.py up` seeds recent booking/state events in an empty
isolated `seatwise-demo` database. The events include lunch/evening peaks,
regional differences and quieter weekends. No raw KTH/HKUST files or ML Python
environment are needed at runtime. Existing databases are preserved; use
`python scripts/demo.py reset --confirm seatwise-demo` only when deliberately
replacing their demo data.
The endpoint and proxy labels are documented in `docs/API.md` and
`docs/evidence/zone-forecast-7d.md`.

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
(seven candidate/persistence ONNX files, six mock ONNX files, `feature_contract.json`,
`backtest.json`), the `CURRENT_RELEASE` pointer, the contract template
`feature_contract.json`, the latest evaluation `backtest.json`, `quality.json`,
and `b1_b2_assumptions.json`. Raw data is ignored; artifacts are small and are
used by the Java `PredictionParityTest` through the `CURRENT_RELEASE` pointer.

The current active versions are the tuned candidates:

```text
b3-2026w51
zone-7d-v2
d1-2026w51
d2-2026w51
```

`b3-2026w51` remains the legacy one-day `DAILY_DEMAND` active version. V34
replaces the active `DAILY_DEMAND_7D` row with `b3-7d-presence-v1` marked
`ROLLED_BACK` and activates `ZONE_FORECAST_7D` for the weekly endpoint. V35
activates `zone-7d-v2` with baseline-plus-residual occupancy. The old B3-7D contracts and artifacts stay for offline comparison and
are not called at runtime. `weekly_forecast.py` trains and evaluates the new
model on the chronological train/calibration/test split, checks g2 calibration
and g3 baseline improvement, and verifies ONNX parity before publishing.

The B1/B2/D3 families currently point at mock versions:

```text
b1-stay-2026w51-mock
b2-noshow-2026w51-mock
d3-waste-2026w51-mock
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
`ASSUMPTION_ONLY`, not a trained model. D3 likewise has no real waste labels and
starts as a formula mock. The six mock versions all use the same named inputs and
outputs as future trained versions; they are internal-only and must not be
presented as measured behaviour.

`kth_grace_simulation.py` writes `artifacts/kth_30_60_simulation.json`. It
uses the KTH 2025-05-05..2025-06-02 window as aggregate occupancy background
and a disclosed synthetic booking/check-in/no-show layer. The same record is
seeded into `simulation_report` and served by the demo path of
`/admin/simulations`. It is a scenario report, not a real-log policy effect.
Confidence is the pre-registered simulation-statistical confidence, capped at
MEDIUM for assumption-only evidence.

Other C3 requests replay `simulation_history_log` rows with source `KTH_FAKE`.
Seed those fake logs after MySQL migrations with:

```sh
uv run python ../scripts/seed-kth-simulation-log.py --from 2025-05-05 --to 2025-06-02
```

This table is an explicitly disclosed fake log input, not the real Seatwise
booking log. C1/C3 waste semantics use D3 expected waste, not historical actual
waste.

## Final 2026w51 model export

The official `main.py` tasks now use the 2026w51 pipeline:

- `quality` runs the six data-quality gates;
- `train` trains in a temporary directory, evaluates all gates, and publishes the seven
  candidate/persistence ONNX files, preserves the six mock ONNX files, and publishes
  `feature_contract.json` and `backtest.json` only when every model passes; a failed
  gate leaves the old artifacts untouched;
- `backtest` trains in a temporary directory, evaluates the latest models, and writes
  `backtest.json` without overwriting production artifacts.

Training uses PyTorch 2.10 (CPU wheels are sufficient). The project `.venv` is the
official offline environment; the backend runtime does not import PyTorch and only
loads the exported ONNX artifacts. The frozen input/output contract and the
“replace ONNX without backend code” boundary are documented in
[docs/ONNX_CONTRACT.md](../docs/ONNX_CONTRACT.md).

D1 does not use B1 or B3 in this release. D2 consumes D1 P50/P90 and a 0.80
utilization proxy label; this is a proxy target, not measured find-seat success.
