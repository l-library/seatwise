"""External calendar features and G3 coverage for the week-3 pipeline.

The data is intentionally coarse: HKUST term/exam/break comes from the parsed
academic calendar, and KTH uses an explicitly approximate hand-curated term
calendar. Public holidays, timetable, weather and events are not integrated.
"""

from __future__ import annotations

from dataclasses import dataclass
from datetime import date, timedelta
import json
from pathlib import Path

import pandas as pd


@dataclass(frozen=True)
class TermRange:
    start: date
    end: date
    phase: str
    term_start: date


@dataclass(frozen=True)
class ExternalFactors:
    as_of: date
    valid_until: date
    sources: tuple[str, ...]
    missing: tuple[str, ...]
    hkust_ranges: tuple[TermRange, ...]
    hkust_span: tuple[date, date] | None
    kth_ranges: tuple[TermRange, ...]
    kth_span: tuple[date, date] | None

    def fresh(self, today: date | None = None) -> bool:
        current = today or date.today()
        return self.as_of <= current <= self.valid_until

    def _phase(self, ranges: tuple[TermRange, ...], span: tuple[date, date] | None,
               day: date) -> tuple[bool, list[float]]:
        if span is None or not (span[0] <= day <= span[1]) or not self.fresh():
            return False, [0.0, 0.0, 0.0]
        phase = "break"
        term_start = None
        selected = next(
            (item for item in ranges
             if item.phase == "exam" and item.start <= day <= item.end), None)
        if selected is None:
            selected = next(
                (item for item in ranges if item.start <= day <= item.end), None)
        if selected is not None:
            phase = selected.phase
            term_start = selected.term_start
        in_term = 1.0 if phase == "in_term" else 0.0
        exam = 1.0 if phase == "exam" else 0.0
        week = 0.0
        if term_start is not None:
            week = min(1.0, max(0.0, (day - term_start).days / 140.0))
        return True, [in_term, exam, week]

    def hkust_features(self, day: date) -> tuple[bool, list[float]]:
        return self._phase(self.hkust_ranges, self.hkust_span, day)

    def kth_features(self, day: date) -> tuple[bool, list[float]]:
        return self._phase(self.kth_ranges, self.kth_span, day)

    def coverage_hkust(self, dates: pd.DatetimeIndex) -> float:
        if len(dates) == 0:
            return 0.0
        available = sum(self.hkust_features(pd.Timestamp(value).date())[0] for value in dates)
        return available / len(dates)

    def coverage_kth(self, timestamps: pd.DatetimeIndex) -> float:
        if len(timestamps) == 0:
            return 0.0
        available = sum(self.kth_features(pd.Timestamp(value).date())[0] for value in timestamps)
        return available / len(timestamps)


def _parse_hkust_calendar(path: Path) -> tuple[TermRange, ...]:
    terms = json.loads(path.read_text(encoding="utf-8"))
    ranges: list[TermRange] = []
    for block in terms.values():
        for term in block.values():
            if "start" not in term or "classes_end" not in term:
                continue
            start = date.fromisoformat(term["start"])
            classes_end = date.fromisoformat(term["classes_end"])
            ranges.append(TermRange(start, classes_end, "in_term", start))
            exam = term.get("exam")
            if exam:
                parts = exam.split("..")
                ranges.append(TermRange(
                    date.fromisoformat(parts[0]), date.fromisoformat(parts[-1]), "exam", start))
    ranges.sort(key=lambda item: item.start)
    return tuple(ranges)


def _parse_kth_calendar(path: Path) -> tuple[TermRange, ...]:
    raw = json.loads(path.read_text(encoding="utf-8"))
    parsed: list[tuple[date, date, str]] = []
    for term in raw.get("ranges", []):
        parsed.append((date.fromisoformat(term["start"]), date.fromisoformat(term["end"]),
                       term["phase"]))
    parsed.sort(key=lambda item: item[0])
    ranges: list[TermRange] = []
    for index, (start, end, phase) in enumerate(parsed):
        term_start = start
        if phase == "exam":
            for prior_start, _, prior_phase in reversed(parsed[:index]):
                if prior_phase == "in_term" and prior_start <= start:
                    term_start = prior_start
                    break
        ranges.append(TermRange(start, end, phase, term_start))
    return tuple(ranges)
    return tuple(ranges)


def _span(ranges: tuple[TermRange, ...]) -> tuple[date, date] | None:
    if not ranges:
        return None
    return min(item.start for item in ranges), max(item.end for item in ranges)


def load_external(data_dir: Path) -> ExternalFactors | None:
    external_dir = data_dir / "external"
    hkust_path = external_dir / "hkust_calendar_terms.json"
    kth_path = external_dir / "kth_term_calendar.json"
    manifest_path = external_dir / "manifest.json"
    if not (hkust_path.is_file() and kth_path.is_file() and manifest_path.is_file()):
        return None
    manifest = json.loads(manifest_path.read_text(encoding="utf-8"))
    hkust_ranges = _parse_hkust_calendar(hkust_path)
    kth_ranges = _parse_kth_calendar(kth_path)
    return ExternalFactors(
        as_of=date.fromisoformat(manifest["as_of"]),
        valid_until=date.fromisoformat(manifest["valid_until"]),
        sources=tuple(manifest.get("sources", [])),
        missing=tuple(manifest.get("missing", [])),
        hkust_ranges=hkust_ranges,
        hkust_span=_span(hkust_ranges),
        kth_ranges=kth_ranges,
        kth_span=_span(kth_ranges),
    )
