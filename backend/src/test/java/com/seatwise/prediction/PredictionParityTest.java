package com.seatwise.prediction;

import static org.junit.jupiter.api.Assertions.assertEquals;

import ai.onnxruntime.OrtException;
import java.io.IOException;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;

@EnabledIfSystemProperty(named = "seatwise.ml.artifacts", matches = ".+")
class PredictionParityTest {

    private static final float[] D1_D2_FEATURES = {
        0.4f, 0.38f, 0.5f, 0.8660254f,
        1, 0, 0, 0, 0, 0, 0,
        1, 0, 0, 0, 0, 0
    };

    @Test
    void scoresExportedCandidateArtifactsWithinPythonParityTolerance() throws IOException, OrtException {
        Path artifacts = Path.of(System.getProperty("seatwise.ml.artifacts"));

        try (OnnxRuntimeScorer scorer = new OnnxRuntimeScorer(artifacts.resolve("b3-demand.onnx"))) {
            assertEquals(755.7107f, scorer.score(new float[]{650, 0, 0, 0, 0, 0, 0}), 1e-3f);
        }
        try (OnnxRuntimeScorer scorer = new OnnxRuntimeScorer(artifacts.resolve("d1-occupancy.onnx"))) {
            assertEquals(0.4f, scorer.score(D1_D2_FEATURES), 1e-3f);
        }
        try (OnnxRuntimeScorer scorer = new OnnxRuntimeScorer(artifacts.resolve("d2-find-seat.onnx"))) {
            assertEquals(0.99989617f, scorer.probability(D1_D2_FEATURES, 1), 1e-3f);
        }
    }
}
