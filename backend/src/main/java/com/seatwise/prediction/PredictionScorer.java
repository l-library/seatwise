package com.seatwise.prediction;

import ai.onnxruntime.OrtException;
import jakarta.annotation.PreDestroy;
import java.nio.file.Path;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/** Loads the exported D1/D2 ONNX artifacts and their feature contract. */
@Component
public class PredictionScorer {

    private static final Logger log = LoggerFactory.getLogger(PredictionScorer.class);
    private static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");

    private final OnnxRuntimeScorer occupancy;
    private final OnnxRuntimeScorer findSeat;
    private final List<String> zoneCategories;
    private final List<String> featureNames;

    public PredictionScorer(PredictionProperties properties, ObjectMapper mapper) {
        OnnxRuntimeScorer loadedOccupancy = null;
        OnnxRuntimeScorer loadedFindSeat = null;
        List<String> loadedZones = List.of();
        List<String> loadedFeatures = List.of();
        for (Path directory : candidateDirs(properties.getModelDir())) {
            try {
                if (loadedOccupancy != null && loadedFindSeat != null) {
                    break;
                }
                JsonNode contract = mapper.readTree(
                        directory.resolve("feature_contract.json").toFile());
                JsonNode d1d2 = contract.path("D1_D2");
                List<String> zones = new ArrayList<>();
                for (JsonNode node : d1d2.path("zone_categories")) {
                    zones.add(node.asString());
                }
                List<String> names = new ArrayList<>();
                for (JsonNode node : d1d2.path("feature_names")) {
                    names.add(node.asString());
                }
                loadedOccupancy = new OnnxRuntimeScorer(
                        directory.resolve("d1-occupancy.onnx"));
                loadedFindSeat = new OnnxRuntimeScorer(
                        directory.resolve("d2-find-seat.onnx"));
                loadedZones = List.copyOf(zones);
                loadedFeatures = List.copyOf(names);
                log.info("prediction scorer loaded D1/D2 from {}", directory);
            } catch (Exception exception) {
                log.warn("prediction artifacts unavailable under {}: {}", directory,
                        exception.getMessage());
            }
        }
        occupancy = loadedOccupancy;
        findSeat = loadedFindSeat;
        zoneCategories = loadedZones;
        featureNames = loadedFeatures;
    }

    private static List<Path> candidateDirs(String configured) {
        List<Path> dirs = new ArrayList<>();
        dirs.add(Path.of(configured));
        dirs.add(Path.of("..", "ml", "artifacts"));
        dirs.add(Path.of("ml", "artifacts"));
        return dirs;
    }

    public boolean available() {
        return occupancy != null && findSeat != null && featureNames.size() == 20;
    }

    public float occupancy(float[] features) throws OrtException {
        if (occupancy == null) {
            throw new IllegalStateException("D1 model is unavailable");
        }
        return occupancy.score(features);
    }

    public float findSeatProbability(float[] features) throws OrtException {
        if (findSeat == null) {
            throw new IllegalStateException("D2 model is unavailable");
        }
        return findSeat.probability(features, 1);
    }

    public List<String> zoneCategories() {
        return zoneCategories;
    }

    public List<String> featureNames() {
        return featureNames;
    }

    public static ZoneId shanghai() {
        return SHANGHAI;
    }

    public static ZonedDateTime local(LocalDateTime utc) {
        return utc.atOffset(java.time.ZoneOffset.UTC).atZoneSameInstant(SHANGHAI);
    }

    @PreDestroy
    public void close() {
        try {
            if (occupancy != null) {
                occupancy.close();
            }
            if (findSeat != null) {
                findSeat.close();
            }
        } catch (OrtException exception) {
            log.warn("prediction scorer close failed: {}", exception.getMessage());
        }
    }
}
