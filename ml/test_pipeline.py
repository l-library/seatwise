import json
from pathlib import Path

import numpy as np
import pandas as pd
import pytest
from sklearn.linear_model import LinearRegression, LogisticRegression

from external import load_external
from main import main
from pipeline import (
    PipelineInputError,
    _assumption_models,
    _export_onnx,
    _daily_demand,
    _daily_model,
    _max_calibration_error,
    _occupancy_models,
    _occupancy_rows,
    _persistence_estimator,
    _quality_records,
    run_backtest,
    run_quality,
)


def test_quality_records_separate_floor_totals_and_find_duplicate_keys() -> None:
    dates = pd.date_range("2024-01-01", periods=30, freq="D")
    hkust = pd.DataFrame([
        {"Date": date, "Floor": floor, "User-Group": group, "User-Count": count}
        for date in dates
        for floor, count in (("G", 5), ("1", 7), ("All-Floors", 9))
        for group in ("Students", "Total")
    ])
    kth_times = pd.date_range("2024-01-01", periods=30 * 24 * 20, freq="3min")
    kth = pd.DataFrame({"time": kth_times, "Zone A": np.full(len(kth_times), 10)})

    records = {record.dimension: record for record in _quality_records(hkust, kth)}

    assert set(records) == {"completeness", "consistency", "validity", "uniqueness", "timeliness", "coverage"}
    assert records["consistency"].passed
    assert "never add floor values" in records["consistency"].disposition
    assert not records["coverage"].passed
    assert "external factors" in records["coverage"].disposition
    assert "freshness" in records["coverage"].disposition

    duplicate_hkust = pd.concat([hkust, hkust.iloc[[0]]], ignore_index=True)
    duplicate_records = {record.dimension: record for record in _quality_records(duplicate_hkust, kth)}
    assert not duplicate_records["uniqueness"].passed


def test_sampling_coverage_does_not_pass_g3_without_external_factors() -> None:
    dates = pd.date_range("2024-01-01", periods=30, freq="D")
    hkust = pd.DataFrame({
        "Date": dates,
        "Floor": "All-Floors",
        "User-Group": "Total",
        "User-Count": 10,
    })
    times = pd.date_range("2024-01-01", periods=30 * 24 * 20, freq="3min")
    keep = np.arange(len(times)) % 8 != 0
    kth = pd.DataFrame({"time": times[keep], "Zone A": 10})

    records = {record.dimension: record for record in _quality_records(hkust, kth)}

    assert records["completeness"].passed
    assert not records["coverage"].passed
    assert records["coverage"].impacted_rows == 30 * 48
    assert "30-minute slot occupancy coverage 100.00%" in records["coverage"].disposition
    assert "G3 coverage 0.00%" in records["coverage"].disposition


def test_quality_coverage_fails_when_zone_slots_are_missing() -> None:
    dates = pd.date_range("2024-01-01", periods=30, freq="D")
    hkust = pd.DataFrame({
        "Date": dates,
        "Floor": "All-Floors",
        "User-Group": "Total",
        "User-Count": 10,
    })
    times = pd.date_range("2024-01-01", periods=30 * 24 * 20, freq="3min")
    values = np.full(len(times), 10.0)
    values[:11 * 24 * 20] = np.nan
    kth = pd.DataFrame({"time": times, "Zone A": values})

    records = {record.dimension: record for record in _quality_records(hkust, kth)}

    assert not records["coverage"].passed
    assert "30-minute slot occupancy coverage 63.33%" in records["coverage"].disposition


def test_daily_demand_uses_deduplicated_all_floors_total() -> None:
    dates = pd.date_range("2014-01-01", periods=14, freq="D")
    hkust = pd.DataFrame([
        {"Date": date, "Floor": floor, "User-Group": "Total", "User-Count": count}
        for date in dates
        for floor, count in (("G", 40), ("1", 30), ("All-Floors", 50))
    ])

    demand = _daily_demand(hkust)

    assert len(demand) > 0
    assert demand["User-Count"].eq(50).all()


def test_persistence_fallback_returns_the_current_utilization_feature() -> None:
    features = np.array([[0.2, 0.1], [0.8, 0.4]], dtype=np.float32)
    estimator = _persistence_estimator(feature_count=2)

    np.testing.assert_allclose(estimator.predict(features), features[:, 0], atol=1e-7)


def test_calibration_error_is_zero_for_a_calibrated_bin() -> None:
    labels = np.array([0, 1, 0, 1])
    probabilities = np.array([0.5, 0.5, 0.5, 0.5])

    assert _max_calibration_error(probabilities, labels) == 0


def test_calibration_error_detects_overconfident_predictions() -> None:
    labels = np.array([0, 0, 0, 1])
    probabilities = np.array([0.9, 0.9, 0.9, 0.9])

    assert _max_calibration_error(probabilities, labels) == 0.65


def test_onnx_export_matches_sklearn_within_contract_tolerance(tmp_path) -> None:
    features = np.array([[0, 0], [0, 1], [1, 0], [1, 1]], dtype=np.float32)
    regression = LinearRegression().fit(features, np.array([0, 1, 1, 2], dtype=np.float32))
    classifier = LogisticRegression(random_state=0).fit(features, np.array([0, 0, 1, 1]))

    regression_error = _export_onnx(
        regression, 2, tmp_path / "regression.onnx", probes=features
    )
    classifier_error = _export_onnx(
        classifier, 2, tmp_path / "classifier.onnx", classifier=True, probes=features
    )

    assert regression_error < 1e-3
    assert classifier_error < 1e-3
    assert (tmp_path / "regression.onnx").is_file()
    assert (tmp_path / "classifier.onnx").is_file()


def test_occupancy_capacity_uses_training_window_only() -> None:
    times = pd.date_range("2025-01-01", periods=20 * 24 * 20, freq="3min")
    values = np.where(np.arange(len(times)) < int(len(times) * 0.70), 20.0, 80.0)
    kth = pd.DataFrame({"time": times, "Zone A": values})

    _, features, _, metadata = _occupancy_rows(kth)

    assert metadata["capacity_proxy"]["Zone A"] == 20
    assert np.isfinite(features).all()


def test_quality_task_writes_six_gate_records_from_local_fixture(tmp_path) -> None:
    data_dir = tmp_path / "source"
    hkust_dir = data_dir / "dataverse-wifi"
    kth_dir = data_dir / "kth"
    hkust_dir.mkdir(parents=True)
    kth_dir.mkdir()
    dates = pd.date_range("2024-01-01", periods=30, freq="D")
    hkust = pd.DataFrame([
        {"Date": date, "Floor": floor, "User-Group": group, "User-Count": count}
        for date in dates
        for floor, count in (("G", 5), ("1", 7), ("All-Floors", 9))
        for group in ("Students", "Total")
    ])
    hkust.to_csv(hkust_dir / "test-wifi-raw.csv", index=False)
    kth_times = pd.date_range("2024-01-01", periods=30 * 24 * 20, freq="3min")
    pd.DataFrame({"time": kth_times, "Zone A": np.full(len(kth_times), 10)}).to_parquet(
        kth_dir / "kth_library_occupancy.parquet",
        index=False,
    )

    summary = run_quality(data_dir, tmp_path / "artifacts")
    report = json.loads((tmp_path / "artifacts" / "quality.json").read_text(encoding="utf-8"))

    assert summary == {"passed": 5, "total": 6}
    assert {record["dimension"] for record in report["records"]} == {
        "completeness", "consistency", "validity", "uniqueness", "timeliness", "coverage",
    }
    assert report["feature_as_of"]


def test_backtest_blocks_export_without_external_factors(tmp_path) -> None:
    data_dir = tmp_path / "source"
    hkust_dir = data_dir / "dataverse-wifi"
    kth_dir = data_dir / "kth"
    hkust_dir.mkdir(parents=True)
    kth_dir.mkdir()
    dates = pd.date_range("2014-01-01", "2019-06-30", freq="D")
    daily = []
    for day_index, date in enumerate(dates):
        count = 500 + 80 * np.sin(2 * np.pi * day_index / 7) + day_index * 0.05
        for floor, scale in (("G", 1.0), ("All-Floors", 1.4)):
            for group in ("Students", "Total"):
                daily.append({
                    "Date": date,
                    "Floor": floor,
                    "User-Group": group,
                    "User-Count": round(count * scale),
                })
    hkust = pd.DataFrame(daily)
    hkust.to_csv(hkust_dir / "test-wifi-raw.csv", index=False)
    kth_times = pd.date_range("2025-01-01", periods=40 * 24 * 20, freq="3min")
    occupancy = 40 + 25 * np.sin(np.arange(len(kth_times)) * 2 * np.pi / (24 * 20))
    kth = pd.DataFrame({"time": kth_times, "Zone A": occupancy})
    kth.to_parquet(kth_dir / "kth_library_occupancy.parquet", index=False)
    output_dir = tmp_path / "artifacts"

    demand = _daily_model(hkust, output_dir, export=False)
    occupancy_models, _ = _occupancy_models(kth, output_dir, export=False)
    d2 = occupancy_models[1]
    assert {model["model"] for model in [demand, *occupancy_models]} == {"B3", "D1", "D2"}
    assert d2["finite_prediction_ratio"] == 1.0
    assert d2["coverage"] == 0.0
    assert d2["gate"] == "FAIL"
    assert not d2["artifact_exported"]

    result = run_backtest(data_dir, output_dir, export=True)
    report = json.loads((output_dir / "backtest.json").read_text(encoding="utf-8"))

    assert result == {
        "evaluated_models": 0, "passed_models": 0,
        "publishable_models": 0, "candidate_artifacts": 0,
    }
    assert report["models"] == []
    assert [record["dimension"] for record in report["blocked_by_quality_gates"]] == ["coverage"]
    assert report["not_trained"]["B1"]
    assert report["not_trained"]["B2"]
    assert report["publishable_models"] == 0
    assert not list(output_dir.glob("*.onnx"))
    assert main([
        "--task", "train", "--data-dir", str(data_dir), "--output-dir", str(output_dir),
    ]) == 1


@pytest.mark.parametrize("bad_count", [np.nan, "not-a-count", np.inf, -np.inf, -1])
def test_invalid_hkust_counts_fail_quality_and_never_become_zero(bad_count) -> None:
    dates = pd.date_range("2024-01-01", periods=30, freq="D")
    bad_date = dates[14]
    hkust = pd.DataFrame([
        {
            "Date": date, "Floor": "All-Floors", "User-Group": group,
            "User-Count": bad_count if date == bad_date and group == "Total" else 10,
        }
        for date in dates
        for group in ("Students", "Total")
    ])
    times = pd.date_range("2024-01-01", periods=30 * 48, freq="30min")
    kth = pd.DataFrame({"time": times, "Zone A": 10})

    records = {record.dimension: record for record in _quality_records(hkust, kth)}
    demand = _daily_demand(hkust)

    assert not records["validity"].passed
    assert records["validity"].impacted_rows == 1
    assert not records["consistency"].passed
    assert records["consistency"].impacted_rows == 1
    if pd.isna(bad_count) or isinstance(bad_count, str):
        assert not records["completeness"].passed
        assert records["completeness"].impacted_rows == 1
    assert bad_date not in set(demand["Date"])
    assert demand["User-Count"].eq(10).all()


def test_daily_demand_preserves_genuine_zero_counts() -> None:
    dates = pd.date_range("2024-01-01", periods=30, freq="D")
    hkust = pd.DataFrame({
        "Date": dates, "Floor": "All-Floors", "User-Group": "Total",
        "User-Count": [0 if index == 14 else 10 for index in range(len(dates))],
    })

    demand = _daily_demand(hkust).set_index("Date")

    assert demand.loc[dates[14], "User-Count"] == 0


def test_occupancy_training_labels_never_cross_the_shared_cutoff() -> None:
    times = pd.date_range("2025-01-01", periods=20 * 24 * 20, freq="3min")
    cutoff = times[int(len(times) * 0.70)]
    kth = pd.DataFrame({"time": times, "Zone A": np.where(times < cutoff, 20.0, 80.0)})

    timestamps, _, _, metadata = _occupancy_rows(kth)
    training = timestamps[timestamps < cutoff.to_datetime64()]

    assert pd.Timestamp(metadata["training_end"]) == cutoff
    assert len(training) > 0
    assert (training + np.timedelta64(30, "m") < cutoff.to_datetime64()).all()
    assert (timestamps >= cutoff.to_datetime64()).any()


def test_occupancy_models_do_not_resplit_after_uneven_zone_cleaning(tmp_path) -> None:
    times = pd.date_range("2025-01-01", periods=20 * 24 * 20, freq="3min")
    values = np.where(times < "2025-01-11", 20.0, 80.0)
    values[times >= "2025-01-15"] = 100.0
    kth = pd.DataFrame({"time": times, "Zone A": values, "Zone B": 10.0})
    cutoff = times[int(len(times) * 0.70)]
    timestamps, _, _, _ = _occupancy_rows(kth)

    models, metadata = _occupancy_models(kth, tmp_path, export=False)

    assert pd.Timestamp(metadata["training_end"]) == cutoff
    assert metadata["capacity_proxy"]["Zone A"] == 80
    for model in models:
        assert model["train_rows"] == int((timestamps < cutoff.to_datetime64()).sum())
        assert model["test_rows"] == int((timestamps >= cutoff.to_datetime64()).sum())
    assert pd.Timestamp(models[0]["test_window"][0]) >= cutoff


def test_occupancy_rejects_missing_holdout_instead_of_moving_cutoff(tmp_path) -> None:
    times = pd.date_range("2025-01-01", periods=20 * 24 * 20, freq="3min")
    values = np.where(times < "2025-01-11", 20.0, 80.0)
    values[times >= "2025-01-15"] = 100.0
    kth = pd.DataFrame({"time": times, "Zone A": values})

    with pytest.raises(PipelineInputError, match="at least 10 training and 10 holdout samples"):
        _occupancy_models(kth, tmp_path, export=False)

def test_external_calendar_features_are_available_for_covered_dates() -> None:
    factors = load_external(Path(__file__).resolve().parent / "data")

    assert factors is not None
    assert factors.fresh()
    assert factors.coverage_hkust(pd.DatetimeIndex(["2019-01-15"])) == 1.0
    assert factors.coverage_kth(pd.DatetimeIndex(["2025-02-03"])) == 1.0
    available, features = factors.hkust_features(pd.Timestamp("2019-01-15").date())
    assert available
    assert len(features) == 3


def test_quality_coverage_passes_with_external_factors() -> None:
    factors = load_external(Path(__file__).resolve().parent / "data")
    if factors is None:
        pytest.skip("external factors are not present")

    dates = pd.date_range("2019-01-07", periods=30, freq="D")
    hkust = pd.DataFrame([
        {"Date": date, "Floor": "All-Floors", "User-Group": group, "User-Count": 10}
        for date in dates
        for group in ("Students", "Total")
    ])
    times = pd.date_range("2025-01-13", periods=30 * 48, freq="30min")
    kth = pd.DataFrame({"time": times, "Zone A": 10})

    records = {record.dimension: record for record in _quality_records(hkust, kth, factors)}

    assert all(record.passed for record in records.values())
    assert "G3 coverage 100.00%" in records["coverage"].disposition


def test_b1_b2_assumptions_are_exported_as_declared_assumptions() -> None:
    assumptions = _assumption_models(Path(__file__).resolve().parent / "data")

    assert assumptions is not None
    assert assumptions["status"] == "ASSUMPTION_ONLY"
    assert assumptions["b1_stay_minutes"]["median"] > 0
    assert assumptions["b2_no_show_rate"]["range"] == [0.08, 0.16]
