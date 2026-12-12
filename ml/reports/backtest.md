# Week 3 backtest

model version: d2-2026w50

## B3 daily demand
- holdout 2018-09-01..2019-06-30, n=303
- MAE model 651.6 vs persistence 835.0
- relative gain 21.9% (target >= 20%)
- zero days clipped to 1: 62

## D1 30-minute occupancy
- alpha 0.9, MAE 0.0813 vs persistence 0.0831
- ratio 0.9776 (target <= 1.10)

## D2 find-seat probability
- event: seat availability = 1 - utilisation, 30 min ahead
- MAE 0.0704, base availability 0.71
- calibration max deviation 2.33 pp (target <= 5 pp)
- calibration curve deciles: 9 bins
- coverage 100.0% (target >= 90%)

## Data window
- HKUST DataSpace WiFi counts (proxy), All-Floors/Total, 2014-02..2022-05
- KTH occupancy (proxy), 6 zones, up to 2025-05-31
- KTH closure days excluded: 81

## Gates
- g1_demand_gain: PASS
- g2_30min_not_worse: PASS
- g2_calibration: PASS
- g2_coverage: PASS

B1/B2 labels come from assumed ranges, not real check-ins; outputs mark proxy metrics.
B1/B2 parameters: see ml/models/b1_b2_assumptions.json.
