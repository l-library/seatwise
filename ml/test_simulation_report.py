import json
from pathlib import Path

ROOT = Path(__file__).resolve().parent
REPORT = ROOT / "artifacts" / "kth_30_60_simulation.json"


def test_demo_report_artifact_is_displayable():
    report = json.loads(REPORT.read_text(encoding="utf-8"))
    assert report["simulation_id"] == "sim_demo_30_60"
    assert report["baseline_policy_version"] == 2
    assert report["candidate_params"] == {"grace_period_minutes": 60}
    assert report["window"] == {
        "from": "2025-05-05", "to": "2025-06-02", "weeks": 4,
    }
    assert report["direction_only"] is False
    assert report["coverage"] >= 0.95
    assert len(report["results"]) == 4
    for row in report["results"]:
        assert row["confidence"] == "MEDIUM"
        assert abs(row["candidate"] - row["baseline"] - row["delta"]) < 1e-8
    assert any("合成行为层" in note for note in report["data_notes"])
    assert any("人工确认" in note for note in report["data_notes"])
