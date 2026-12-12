package com.seatwise.prediction;

import ai.onnxruntime.OnnxTensor;
import ai.onnxruntime.OrtEnvironment;
import ai.onnxruntime.OrtSession;
import java.io.File;
import java.nio.file.Path;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * D2 scorer backed by the ONNX artefact exported from ml/models (ADR-2).
 * The contract (mean/std, feature order) is read from the same directory so Java
 * and Python cannot drift silently.
 */
@Component
public class PredictionScorer {

    private static final Logger log = LoggerFactory.getLogger(PredictionScorer.class);
    private static final int FEATURE_COUNT = 13;

    private final OrtEnvironment environment = OrtEnvironment.getEnvironment();
    private OrtSession session;
    private double[] mean;
    private double[] std;
    private String modelVersion = "unavailable";

    public PredictionScorer(@Value("${seatwise.prediction.model-dir:../ml/models}") String modelDir) {
        load(Path.of(modelDir));
        if (!available()) {
            // Running `mvnw -f backend/pom.xml` from the repo root shifts the working directory.
            load(Path.of("ml", "models"));
        }
    }

    private void load(Path directory) {
        try {
            ObjectMapper mapper = new ObjectMapper();
            JsonNode contract = mapper.readTree(new File(directory.toFile(), "d2_contract.json"));
            mean = toArray(contract.get("mean"));
            std = toArray(contract.get("std"));
            modelVersion = contract.get("model_version").asString();
            session = environment.createSession(directory.resolve("d2_find_seat.onnx").toString(),
                    new OrtSession.SessionOptions());
            log.info("prediction scorer loaded model {} from {}", modelVersion, directory);
        } catch (Exception exception) {
            log.warn("prediction model unavailable under {}: {}", directory, exception.getMessage());
        }
    }

    public boolean available() {
        return session != null;
    }

    public String modelVersion() {
        return modelVersion;
    }

    public double score(double[] rawFeatures) {
        if (session == null) {
            throw new IllegalStateException("prediction model is not loaded");
        }
        if (rawFeatures.length != FEATURE_COUNT) {
            throw new IllegalArgumentException("expected " + FEATURE_COUNT + " features");
        }
        float[][] standardized = new float[1][FEATURE_COUNT];
        for (int index = 0; index < FEATURE_COUNT; index++) {
            standardized[0][index] = (float) ((rawFeatures[index] - mean[index]) / std[index]);
        }
        try (OnnxTensor tensor = OnnxTensor.createTensor(environment, standardized);
                OrtSession.Result result = session.run(Map.of("features", tensor))) {
            Object value = result.get(0).getValue();
            float[][] output = (float[][]) value;
            return Math.max(0.0, Math.min(1.0, output[0][0]));
        } catch (Exception exception) {
            throw new IllegalStateException("ONNX scoring failed", exception);
        }
    }

    private static double[] toArray(JsonNode node) {
        double[] values = new double[node.size()];
        for (int index = 0; index < values.length; index++) {
            values[index] = node.get(index).asDouble();
        }
        return values;
    }
}
