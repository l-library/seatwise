package com.seatwise.prediction;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import ai.onnxruntime.OrtException;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;

/** ADR-2: Java ONNX Runtime must match the Python export within 1e-3. */
class PredictionParityTest {

    private static final float[] B3_FEATURES = {
        650, 0, 0, 0, 0, 0, 0, 1, 0, 0.1f
    };

    private static final float[] D1_D2_FEATURES = {
        0.4f, 0.38f, 0.5f, 0.8660254f,
        1, 0, 0, 0, 0, 0, 0,
        1, 0, 0, 0, 0, 0,
        0, 1, 0.2f
    };

    @Test
    void scoresExportedCandidateArtifactsWithinPythonParityTolerance() throws IOException, OrtException {
        Path artifacts = Path.of(System.getProperty("seatwise.ml.artifacts", "../ml/artifacts"));
        assumeTrue(Files.isDirectory(artifacts), "ML artifacts not present at " + artifacts);

        try (OnnxRuntimeScorer scorer = new OnnxRuntimeScorer(artifacts.resolve("b3-demand.onnx"))) {
            assertEquals(1844.0227f, scorer.score(B3_FEATURES), 1e-3f);
        }
        try (OnnxRuntimeScorer scorer = new OnnxRuntimeScorer(artifacts.resolve("d1-occupancy.onnx"))) {
            assertEquals(0.4f, scorer.score(D1_D2_FEATURES), 1e-3f);
        }
        try (OnnxRuntimeScorer scorer = new OnnxRuntimeScorer(artifacts.resolve("d2-find-seat-test.onnx"))) {
            assertEquals(0.9954971f, scorer.probability(D1_D2_FEATURES, 1), 1e-3f);
        }
    }
}
