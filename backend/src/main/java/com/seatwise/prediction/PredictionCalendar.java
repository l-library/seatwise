package com.seatwise.prediction;

import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/** Reads the labelled approximate calendar used by D1/D2 and checks manifest freshness. */
@Component
public class PredictionCalendar {

    private static final Logger log = LoggerFactory.getLogger(PredictionCalendar.class);
    private static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");

    private record Range(LocalDate start, LocalDate end, String phase, LocalDate termStart) {
    }

    private final List<Range> ranges;
    private final LocalDate minDate;
    private final LocalDate maxDate;
    private final LocalDate asOf;
    private final LocalDate validUntil;
    private final List<String> missing;

    public PredictionCalendar(PredictionProperties properties, ObjectMapper mapper) {
        List<Range> loaded = new ArrayList<>();
        LocalDate min = null;
        LocalDate max = null;
        LocalDate loadedAsOf = null;
        LocalDate loadedValidUntil = null;
        List<String> loadedMissing = List.of();
        for (var directory : candidateDirs(properties.getCalendarDir())) {
            try {
                JsonNode calendar = mapper.readTree(
                        directory.resolve("kth_term_calendar.json").toFile());
                List<Range> raw = new ArrayList<>();
                for (JsonNode node : calendar.path("ranges")) {
                    raw.add(new Range(LocalDate.parse(node.path("start").asString()),
                            LocalDate.parse(node.path("end").asString()),
                            node.path("phase").asString(), null));
                }
                raw.sort(Comparator.comparing(Range::start));
                for (int index = 0; index < raw.size(); index++) {
                    Range item = raw.get(index);
                    LocalDate termStart = item.start();
                    if ("exam".equals(item.phase())) {
                        LocalDate found = item.start();
                        for (int prior = index - 1; prior >= 0; prior--) {
                            Range candidate = raw.get(prior);
                            if ("in_term".equals(candidate.phase())
                                    && !candidate.start().isAfter(item.start())) {
                                found = candidate.start();
                                break;
                            }
                        }
                        termStart = found;
                    }
                    loaded.add(new Range(item.start(), item.end(), item.phase(), termStart));
                }
                JsonNode manifest = mapper.readTree(directory.resolve("manifest.json").toFile());
                loadedAsOf = LocalDate.parse(manifest.path("as_of").asString());
                loadedValidUntil = LocalDate.parse(manifest.path("valid_until").asString());
                loadedMissing = new ArrayList<>();
                for (JsonNode node : manifest.path("missing")) {
                    loadedMissing.add(node.asString());
                }
                if (!loaded.isEmpty()) {
                    min = loaded.stream().map(Range::start).min(LocalDate::compareTo).orElse(null);
                    max = loaded.stream().map(Range::end).max(LocalDate::compareTo).orElse(null);
                }
                break;
            } catch (Exception exception) {
                log.warn("prediction calendar unavailable under {}: {}", directory,
                        exception.getMessage());
            }
        }
        ranges = List.copyOf(loaded);
        minDate = min;
        maxDate = max;
        asOf = loadedAsOf;
        validUntil = loadedValidUntil;
        missing = List.copyOf(loadedMissing);
    }

    private static List<java.nio.file.Path> candidateDirs(String configured) {
        List<java.nio.file.Path> dirs = new ArrayList<>();
        dirs.add(java.nio.file.Path.of(configured));
        dirs.add(java.nio.file.Path.of("..", "ml", "data", "external"));
        dirs.add(java.nio.file.Path.of("ml", "data", "external"));
        return dirs;
    }

    public boolean fresh() {
        LocalDate today = LocalDate.now(SHANGHAI);
        return asOf != null && validUntil != null && !today.isBefore(asOf) && !today.isAfter(validUntil);
    }

    public boolean available(LocalDate date) {
        return fresh() && minDate != null && !date.isBefore(minDate) && !date.isAfter(maxDate);
    }

    public Optional<double[]> features(LocalDate date) {
        if (!available(date)) {
            return Optional.empty();
        }
        Range selected = null;
        for (Range item : ranges) {
            if ("exam".equals(item.phase()) && !date.isBefore(item.start())
                    && !date.isAfter(item.end())) {
                selected = item;
                break;
            }
        }
        if (selected == null) {
            for (Range item : ranges) {
                if (!date.isBefore(item.start()) && !date.isAfter(item.end())) {
                    selected = item;
                    break;
                }
            }
        }
        double inTerm = selected != null && "in_term".equals(selected.phase()) ? 1.0 : 0.0;
        double exam = selected != null && "exam".equals(selected.phase()) ? 1.0 : 0.0;
        double week = 0.0;
        if (selected != null) {
            week = Math.min(1.0, Math.max(0.0,
                    java.time.temporal.ChronoUnit.DAYS.between(selected.termStart(), date) / 140.0));
        }
        return Optional.of(new double[]{inTerm, exam, week});
    }

    public List<String> missing() {
        return missing;
    }

    public LocalDate asOf() {
        return asOf;
    }

    public LocalDate validUntil() {
        return validUntil;
    }

    public boolean loaded() {
        return asOf != null && validUntil != null && !ranges.isEmpty();
    }
}
