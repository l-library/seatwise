package com.seatwise.prediction;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import ai.onnxruntime.OrtException;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** ADR-2: Java ONNX Runtime must match the exported multi-head artifacts. */
class PredictionParityTest {

    @Test
    void scoresExportedCandidateAndPersistenceArtifactsWithinPythonParityTolerance()
            throws IOException, OrtException {
        Path artifacts = Path.of(System.getProperty("seatwise.ml.artifacts", "../ml/artifacts"));
        assumeTrue(Files.isDirectory(artifacts), "ML artifacts not present at " + artifacts);

        Map<String, float[]> b3 = Map.of(
                "sequence", new float[28 * 13],
                "context", new float[41],
                "timetable_context", new float[7],
                "holiday_context", new float[2]);
        Map<String, float[]> d1 = Map.of(
                "sequence", new float[24 * 10],
                "target_features", new float[4 * 9],
                "zone_features", new float[7],
                "external_context", new float[3]);
        Map<String, float[]> d2 = Map.of(
                "d1_quantiles", new float[2],
                "seat_context", new float[4],
                "target_features", new float[9],
                "zone_features", new float[6],
                "d1_path", new float[4 * 2]);

        try (OnnxRuntimeScorer scorer = new OnnxRuntimeScorer(
                artifacts.resolve("b3-demand-2026w51.onnx"))) {
            assertArrayEquals(new float[]{999.1022f, 1368.6418f},
                    scorer.run("quantiles", b3), 1e-3f);
        }
        try (OnnxRuntimeScorer scorer = new OnnxRuntimeScorer(
                artifacts.resolve("b3-demand-persistence.onnx"))) {
            assertArrayEquals(new float[]{0.0f, 0.0f},
                    scorer.run("quantiles", b3), 1e-3f);
        }
        try (OnnxRuntimeScorer scorer = new OnnxRuntimeScorer(
                artifacts.resolve("d1-occupancy-2026w51.onnx"))) {
            assertArrayEquals(new float[]{
                    0.0f, 0.0316474f, 0.0f, 0.0316474f,
                    0.0f, 0.0316474f, 0.0f, 0.0316474f},
                    scorer.run("quantiles", d1), 1e-3f);
        }
        try (OnnxRuntimeScorer scorer = new OnnxRuntimeScorer(
                artifacts.resolve("d1-occupancy-persistence.onnx"))) {
            assertArrayEquals(new float[8], scorer.run("quantiles", d1), 1e-3f);
        }
        try (OnnxRuntimeScorer scorer = new OnnxRuntimeScorer(
                artifacts.resolve("d2-find-seat-2026w51.onnx"))) {
            assertArrayEquals(new float[]{0.0913631f, 0.9086369f},
                    scorer.run("probabilities", d2), 1e-3f);
        }
        try (OnnxRuntimeScorer scorer = new OnnxRuntimeScorer(
                artifacts.resolve("d2-find-seat-persistence.onnx"))) {
            assertArrayEquals(new float[]{0.0402558f, 0.9597442f},
                    scorer.run("probabilities", d2), 1e-3f);
        }

        Map<String, float[]> b3Reserved = new HashMap<>(b3);
        b3Reserved.put("timetable_context", new float[]{1, 1, 1, 1, 1, 1, 1});
        b3Reserved.put("holiday_context", new float[]{1, 1});
        try (OnnxRuntimeScorer scorer = new OnnxRuntimeScorer(
                artifacts.resolve("b3-demand-2026w51.onnx"))) {
            assertArrayEquals(new float[]{999.1022f, 1368.6418f},
                    scorer.run("quantiles", b3Reserved), 1e-3f);
        }
        Map<String, float[]> d1Reserved = new HashMap<>(d1);
        d1Reserved.put("external_context", new float[]{1, 1, 1});
        try (OnnxRuntimeScorer scorer = new OnnxRuntimeScorer(
                artifacts.resolve("d1-occupancy-2026w51.onnx"))) {
            assertArrayEquals(new float[]{
                    0.0f, 0.0316474f, 0.0f, 0.0316474f,
                    0.0f, 0.0316474f, 0.0f, 0.0316474f},
                    scorer.run("quantiles", d1Reserved), 1e-3f);
        }
        Map<String, float[]> d2Reserved = new HashMap<>(d2);
        d2Reserved.put("d1_path", new float[]{1, 1, 1, 1, 1, 1, 1, 1});
        try (OnnxRuntimeScorer scorer = new OnnxRuntimeScorer(
                artifacts.resolve("d2-find-seat-2026w51.onnx"))) {
            assertArrayEquals(new float[]{0.0913631f, 0.9086369f},
                    scorer.run("probabilities", d2Reserved), 1e-3f);
        }
    }
}
