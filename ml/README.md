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
uv run python kth_grace_simulation.py   # offline KTH 30->60 demo simulation report
uv run python experiments/b3_7d_quantile_data.py   # B3-7D 7-day ratio dataset
uv run python experiments/train_export_b3_7d.py   # B3-7D ONNX + metrics
uv run pytest -q
```

Defaults: `--data-dir ml/data`, `--output-dir ml/artifacts`.

## Long-horizon v1 demo inputs

The long-horizon API calls `b3-demand-7d-2026w51.onnx` once. The ONNX itself
performs the seven-day rollout and returns P50/P90 demand ratios relative to the
preceding 28-day mean; the backend does not loop over B3. For a local demo, seed
the KTH baseline and the 28-day B3 demand background after starting MySQL:

```bash
cd ml
uv run python ../scripts/seed-kth-simulation-log.py --from 2025-05-05 --to 2025-06-02
uv run python ../scripts/seed-daily-demand-history.py
```

The second script remaps 28 days of HKUST daily demand onto the KTH dates. That
is an explicit cross-dataset ratio-transfer demo, not observed demand for those
dates. With both raw datasets and `ml/.venv` present, `python scripts/demo.py up`
and `reset` run both seed scripts automatically for the isolated `seatwise-demo`
project. To run them manually against that project:

```bash
cd ml
uv run python ../scripts/seed-kth-simulation-log.py --project seatwise-demo --env-file .env.demo --from 2025-05-05 --to 2025-06-02
uv run python ../scripts/seed-daily-demand-history.py --project seatwise-demo --env-file .env.demo
```

The backend endpoint and its proxy labels are documented in
`docs/API.md` and `docs/evidence/long-horizon.md`.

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
b3-7d-presence-v1
d1-2026w51
d2-2026w51
```

`b3-2026w51` remains the legacy one-day `DAILY_DEMAND` active version;
V33 replaces `b3-7d-2026w51` with `b3-7d-presence-v1` for the long-horizon
endpoint. It keeps the existing ONNX artifact and versions the attendance-input
mean normalization in registry metadata (`input_reference_demand=3188.109375`).
B3-7D outputs `[batch, 7, 2]` ratios and does not have a persistence artifact.
Run `ml/.venv/bin/python scripts/check_weekly_demand_scale.py` from the repository
root after building the B3-7D dataset to reproduce the adapter's held-out G1 and
scale-invariance checks.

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
