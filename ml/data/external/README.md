# External factors (week 3)

All pipeline data references start from `ml/data`:

```
ml/data/
├── dataverse_files/              # HKUST daily WiFi counts (raw, gitignored)
├── kth/                          # KTH occupancy parquet (raw, gitignored)
└── external/                     # this directory (committed)
    ├── hkust_calendar_terms.json # parsed HKUST term/exam/break intervals
    ├── kth_term_calendar.json    # approximate KTH terms (labelled approximate)
    ├── b1_b2_assumptions.json    # B1/B2 assumption ranges, no real labels
    └── manifest.json             # as_of / valid_until / missing sources
```

## What is used

- **HKUST**: `AcademicCalendarPort.phaseOf(date)`-equivalent features: `in_term`, `exam`,
  `week_of_term_norm`. Term/exam/break dates come from `hkust_calendar_terms.json`.
- **KTH**: the same three features from an **approximate** KTH term calendar
  (`kth_term_calendar.json`); it is hand-curated for 2024-2027 (the 2024-2025 data
  window plus a labelled 2026-2027 runtime approximation) and is explicitly
  labelled approximate. KTH exam periods are not modelled; `exam` is an
  HKUST-only feature.
- **Coverage (G3)**: fraction of zone × 30-minute samples whose date is covered by the
  corresponding calendar, plus the manifest `valid_until` freshness check. The exact
  target is ≥ 90%; sampling completeness alone is never used as coverage.

## What is missing (declared, not fabricated)

- public holidays (HK/Sweden), timetable, weather, campus events;
- therefore this is a **course-level approximation**, not an official academic calendar
  integration. `manifest.json` lists the missing sources and `valid_until`.

`b1_b2_assumptions.json` records B1 stay-duration and B2 no-show assumption ranges.
They are not training labels; reports and UI must state that they are assumed.

To refresh, replace `hkust_calendar_terms.json` / `kth_term_calendar.json` and bump
`manifest.json`'s `as_of` / `valid_until`.
