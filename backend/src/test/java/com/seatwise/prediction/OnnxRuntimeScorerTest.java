package com.seatwise.prediction;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import ai.onnxruntime.OrtException;
import java.io.IOException;
import java.net.URISyntaxException;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;

class OnnxRuntimeScorerTest {

    @Test
    void scoresRegressionWithTheExportedFeatureShape() throws IOException, OrtException, URISyntaxException {
        Path model = Path.of(getClass().getResource("/linear-regression.onnx").toURI());
        try (OnnxRuntimeScorer scorer = new OnnxRuntimeScorer(model)) {
            assertEquals(14.0f, scorer.score(new float[]{2.0f, 3.0f}), 1e-5f);
            assertThrows(IllegalArgumentException.class, () -> scorer.score(new float[]{2.0f}));
            assertThrows(IllegalArgumentException.class, () -> scorer.score(new float[]{Float.NaN, 3.0f}));
        }
    }

    @Test
    void scoresClassifierProbabilityFromTheNamedOutput() throws IOException, OrtException, URISyntaxException {
        Path model = Path.of(getClass().getResource("/logistic-classifier.onnx").toURI());
        try (OnnxRuntimeScorer scorer = new OnnxRuntimeScorer(model)) {
            assertEquals(0.49999923f, scorer.probability(new float[]{0.5f, 0.5f}, 1), 1e-5f);
            assertThrows(IllegalArgumentException.class, () -> scorer.probability(new float[]{0.5f, 0.5f}, 2));
        }
    }

    @Test
    void reportsMissingModelWithoutFallback() {
        assertThrows(IOException.class, () -> new OnnxRuntimeScorer(Path.of("missing-model.onnx")));
    }
}
