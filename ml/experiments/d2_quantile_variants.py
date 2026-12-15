"""D2 class-weight and calibration sweep."""

from __future__ import annotations

import json
import sys
from pathlib import Path

from sklearn.calibration import CalibratedClassifierCV
from sklearn.linear_model import LogisticRegression
from sklearn.preprocessing import StandardScaler

ROOT = Path(__file__).resolve().parents[1]
if str(ROOT) not in sys.path:
    sys.path.insert(0, str(ROOT))

from d2_quantile_experiment import evaluate, build_xy

OUTPUT = ROOT / "artifacts" / "d1-experiments"


def main() -> None:
    x_val, y_val = build_xy(OUTPUT / "d1_ar_no_external.npz", "validation")
    x_test, y_test = build_xy(OUTPUT / "d1_ar_no_external.npz", "test")
    scaler = StandardScaler().fit(x_val)
    x_val = scaler.transform(x_val)
    x_test = scaler.transform(x_test)
    results = {}
    for weight in (3, 5, 10, 20):
        estimator = LogisticRegression(
            class_weight={0: weight, 1: 1}, max_iter=2000, solver="lbfgs")
        estimator.fit(x_val, y_val)
        results[f"logistic_weight_{weight}_raw"] = {
            "validation": evaluate(y_val, estimator.predict_proba(x_val)[:, 1]),
            "test": evaluate(y_test, estimator.predict_proba(x_test)[:, 1]),
        }
        for method in ("sigmoid", "isotonic"):
            calibrated = CalibratedClassifierCV(estimator, method=method, cv=5)
            calibrated.fit(x_val, y_val)
            results[f"logistic_weight_{weight}_{method}"] = {
                "validation": evaluate(y_val, calibrated.predict_proba(x_val)[:, 1]),
                "test": evaluate(y_test, calibrated.predict_proba(x_test)[:, 1]),
            }
    (OUTPUT / "d2_variants.json").write_text(
        json.dumps(results, indent=2) + "\n", encoding="utf-8")
    for name, result in results.items():
        test = result["test"]
        print(name, round(test["brier"], 5), round(test["calibration_error"], 4),
              round(test["auc"], 5), round(test["mean_probability"], 4))


if __name__ == "__main__":
    main()
