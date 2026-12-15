import numpy as np

from experiments.train_d2_final import metrics, metrics_by_zone


def test_zone_metrics_reveal_mixed_calibration_gap():
    labels = np.array([0, 0, 1, 1])
    probability = np.array([0.5, 0.5, 0.5, 0.5])
    zones = np.array([0, 0, 1, 1])

    overall = metrics(labels, probability)
    by_zone = metrics_by_zone(labels, probability, zones, ["A", "B"])

    assert overall["calibration_gap_pp"] == 0.0
    assert by_zone["A"]["calibration_gap_pp"] == 50.0
    assert by_zone["B"]["calibration_gap_pp"] == 50.0
