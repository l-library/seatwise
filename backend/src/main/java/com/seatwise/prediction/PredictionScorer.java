package com.seatwise.prediction;

import ai.onnxruntime.OrtException;
import jakarta.annotation.PreDestroy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/** Loads feature contracts and D1/D2 ONNX artifacts by the active model version's file name. */
@Component
public class PredictionScorer {

    private static final Logger log = LoggerFactory.getLogger(PredictionScorer.class);
    private static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");

    private final List<Path> directories;
    private final Map<String, OnnxRuntimeScorer> artifacts = new ConcurrentHashMap<>();
    private final List<String> zoneCategories;
    private final List<String> featureNames;

    public PredictionScorer(PredictionProperties properties, ObjectMapper mapper) {
        directories = candidateDirs(properties.getModelDir());
        List<String> loadedZones = List.of();
        List<String> loadedFeatures = List.of();
        for (Path directory : directories) {
            try {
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
                loadedZones = List.copyOf(zones);
                loadedFeatures = List.copyOf(names);
                log.info("prediction feature contract loaded from {}", directory);
                break;
            } catch (Exception exception) {
                log.warn("feature contract unavailable under {}: {}", directory,
                        exception.getMessage());
            }
        }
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

    public boolean available(String artifactFile) {
        if (featureNames.size() != 20 || artifactFile == null || artifactFile.isBlank()) {
            return false;
        }
        try {
            artifact(artifactFile);
            return true;
        } catch (RuntimeException exception) {
            log.warn("prediction artifact unavailable: {} ({})", artifactFile,
                    exception.getMessage());
            return false;
        }
    }

    public float occupancy(String artifactFile, float[] features) throws OrtException {
        return artifact(artifactFile).score(features);
    }

    public float findSeatProbability(String artifactFile, float[] features) throws OrtException {
        return artifact(artifactFile).probability(features, 1);
    }

    private OnnxRuntimeScorer artifact(String artifactFile) {
        if (artifactFile == null || artifactFile.isBlank()
                || !Path.of(artifactFile).getFileName().toString().equals(artifactFile)
                || ".".equals(artifactFile) || "..".equals(artifactFile)) {
            throw new IllegalArgumentException("invalid model artifact file: " + artifactFile);
        }
        return artifacts.computeIfAbsent(artifactFile, this::loadArtifact);
    }

    private OnnxRuntimeScorer loadArtifact(String artifactFile) {
        for (Path directory : directories) {
            Path path = directory.resolve(artifactFile);
            if (!Files.isRegularFile(path)) {
                continue;
            }
            try {
                OnnxRuntimeScorer scorer = new OnnxRuntimeScorer(path);
                log.info("prediction artifact loaded from {}", path);
                return scorer;
            } catch (Exception exception) {
                throw new IllegalStateException("cannot load " + path, exception);
            }
        }
        throw new IllegalStateException("model artifact not found: " + artifactFile);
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
        for (OnnxRuntimeScorer scorer : artifacts.values()) {
            try {
                scorer.close();
            } catch (OrtException exception) {
                log.warn("prediction scorer close failed: {}", exception.getMessage());
            }
        }
        artifacts.clear();
    }
}
