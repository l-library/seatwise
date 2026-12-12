package com.seatwise.prediction;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/** ADR-2: Java ONNX Runtime must match the Python export within 1e-3. */
class PredictionParityTest {

    private static final Path MODELS = Path.of("..", "ml", "models");

    @Test
    void javaMatchesPythonWithinTolerance() throws Exception {
        PredictionScorer scorer = new PredictionScorer(MODELS.toString());
        assertTrue(scorer.available(), "ONNX model should load from " + MODELS);

        JsonNode fixture = new ObjectMapper().readTree(MODELS.resolve("parity.json").toFile());
        double tolerance = fixture.get("tolerance").asDouble();
        JsonNode features = fixture.get("features");
        JsonNode expected = fixture.get("expected");

        for (int row = 0; row < features.size(); row++) {
            double[] raw = new double[features.get(row).size()];
            for (int column = 0; column < raw.length; column++) {
                raw[column] = features.get(row).get(column).asDouble();
            }
            assertEquals(expected.get(row).asDouble(), scorer.score(raw), tolerance,
                    "row " + row + " drifted from the Python score");
        }
    }
}
