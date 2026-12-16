package com.seatwise.prediction;

import ai.onnxruntime.OrtException;
import jakarta.annotation.PreDestroy;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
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

/** Loads feature contracts and ONNX artifacts by the active model version's file name. */
@Component
public class PredictionScorer {

    private static final Logger log = LoggerFactory.getLogger(PredictionScorer.class);
    private static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");

    private final List<Path> directories;
    private final Map<String, OnnxRuntimeScorer> artifacts = new ConcurrentHashMap<>();
    private final List<String> zoneCategories;

    public PredictionScorer(PredictionProperties properties, ObjectMapper mapper) {
        directories = candidateDirs(properties.getModelDir());
        List<String> loadedZones = List.of();
        for (Path directory : directories) {
            try {
                JsonNode contract = mapper.readTree(
                        directory.resolve("feature_contract.json").toFile());
                JsonNode d1 = contract.path("D1");
                List<String> zones = new ArrayList<>();
                for (JsonNode node : d1.path("zone_categories")) {
                    zones.add(node.asString());
                }
                if (!zones.isEmpty()) {
                    loadedZones = List.copyOf(zones);
                    log.info("prediction feature contract loaded from {}", directory);
                    break;
                }
            } catch (Exception exception) {
                log.warn("feature contract unavailable under {}: {}", directory,
                        exception.getMessage());
            }
        }
        zoneCategories = loadedZones;
    }

    private static List<Path> candidateDirs(String configured) {
        List<Path> dirs = new ArrayList<>();
        for (Path root : List.of(
                Path.of(configured), Path.of("..", "ml", "artifacts"),
                Path.of("ml", "artifacts"))) {
            Path release = resolveModelDirectory(root);
            if (!dirs.contains(release)) {
                dirs.add(release);
            }
            if (!dirs.contains(root)) {
                dirs.add(root);
            }
        }
        return dirs;
    }

    /** Resolve CURRENT_RELEASE once; the scorer pins that release for its lifetime. */
    public static Path resolveModelDirectory(Path root) {
        Path pointer = root.resolve("CURRENT_RELEASE");
        if (!Files.isRegularFile(pointer)) {
            return root;
        }
        try {
            String relative = Files.readString(pointer, StandardCharsets.UTF_8).trim();
            Path release = root.resolve(relative).normalize();
            if (!relative.isEmpty() && release.startsWith(root.normalize())
                    && Files.isDirectory(release)) {
                return release;
            }
        } catch (IOException exception) {
            log.warn("prediction release pointer unavailable: {}", exception.getMessage());
        }
        return root;
    }

    public boolean available(String artifactFile) {
        if (artifactFile == null || artifactFile.isBlank()) {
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

    public float[] quantiles(String artifactFile, Map<String, float[]> inputs)
            throws OrtException {
        return artifact(artifactFile).run("quantiles", inputs);
    }

    public float findSeatProbability(String artifactFile, Map<String, float[]> inputs)
            throws OrtException {
        return artifact(artifactFile).probability(inputs, 1);
    }

    /** Run a named output for an internal model family with the same contract loader. */
    public float[] run(String artifactFile, String outputName, Map<String, float[]> inputs)
            throws OrtException {
        return artifact(artifactFile).run(outputName, inputs);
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
