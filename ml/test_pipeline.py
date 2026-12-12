import json

import numpy as np
import pandas as pd
from sklearn.linear_model import LinearRegression, LogisticRegression

from pipeline import (
    _export_onnx,
    _daily_demand,
    _max_calibration_error,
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
    assert records["coverage"].passed

    duplicate_hkust = pd.concat([hkust, hkust.iloc[[0]]], ignore_index=True)
    duplicate_records = {record.dimension: record for record in _quality_records(duplicate_hkust, kth)}
    assert not duplicate_records["uniqueness"].passed


def test_quality_coverage_uses_30_minute_slots_not_raw_sample_frequency() -> None:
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
    assert records["coverage"].passed
    assert "30-minute slot occupancy coverage 100.00%" in records["coverage"].disposition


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

    assert summary == {"passed": 6, "total": 6}
    assert {record["dimension"] for record in report["records"]} == {
        "completeness", "consistency", "validity", "uniqueness", "timeliness", "coverage",
    }
    assert report["feature_as_of"]


def test_backtest_runs_all_supported_models_on_local_fixture(tmp_path) -> None:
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
    pd.DataFrame(daily).to_csv(hkust_dir / "test-wifi-raw.csv", index=False)
    kth_times = pd.date_range("2025-01-01", periods=40 * 24 * 20, freq="3min")
    occupancy = 40 + 25 * np.sin(np.arange(len(kth_times)) * 2 * np.pi / (24 * 20))
    pd.DataFrame({"time": kth_times, "Zone A": occupancy}).to_parquet(
        kth_dir / "kth_library_occupancy.parquet",
        index=False,
    )

    result = run_backtest(data_dir, tmp_path / "artifacts", export=False)
    report = json.loads((tmp_path / "artifacts" / "backtest.json").read_text(encoding="utf-8"))

    assert result["evaluated_models"] == 3
    assert {model["model"] for model in report["models"]} == {"B3", "D1", "D2"}
    assert report["not_trained"]["B1"]
    assert report["not_trained"]["B2"]
    assert report["publishable_models"] == 0
