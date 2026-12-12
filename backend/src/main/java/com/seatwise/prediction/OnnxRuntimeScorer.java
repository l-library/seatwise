package com.seatwise.prediction;

import ai.onnxruntime.OnnxTensor;
import ai.onnxruntime.OrtEnvironment;
import ai.onnxruntime.OrtException;
import ai.onnxruntime.OrtSession;
import ai.onnxruntime.TensorInfo;
import java.io.IOException;
import java.nio.FloatBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;

/** Runs a single feature vector through an exported ONNX regression or classifier. */
public final class OnnxRuntimeScorer implements AutoCloseable {

    private final OrtEnvironment environment;
    private final OrtSession session;
    private final String inputName;
    private final String regressionOutput;
    private final String probabilityOutput;
    private final int featureCount;

    public OnnxRuntimeScorer(Path modelPath) throws IOException, OrtException {
        Objects.requireNonNull(modelPath);
        if (!Files.isRegularFile(modelPath)) {
            throw new IOException("ONNX model file does not exist: " + modelPath);
        }
        environment = OrtEnvironment.getEnvironment();
        try (OrtSession.SessionOptions options = new OrtSession.SessionOptions()) {
            session = environment.createSession(modelPath.toString(), options);
        }
        Map.Entry<String, ai.onnxruntime.NodeInfo> input = session.getInputInfo().entrySet().iterator().next();
        inputName = input.getKey();
        if (!(input.getValue().getInfo() instanceof TensorInfo tensorInfo)) {
            session.close();
            throw new IllegalArgumentException("ONNX model input must be a tensor.");
        }
        long[] shape = tensorInfo.getShape();
        if (shape.length != 2 || shape[1] < 1 || shape[1] > Integer.MAX_VALUE) {
            session.close();
            throw new IllegalArgumentException("ONNX model input must have shape [batch, features].");
        }
        featureCount = (int) shape[1];
        regressionOutput = session.getOutputNames().stream()
                .filter(name -> !name.toLowerCase(Locale.ROOT).contains("label")
                        && !name.toLowerCase(Locale.ROOT).contains("probab"))
                .findFirst()
                .orElse(null);
        probabilityOutput = session.getOutputNames().stream()
                .filter(name -> name.toLowerCase(Locale.ROOT).contains("probab"))
                .findFirst()
                .orElse(null);
    }

    public float score(float[] features) throws OrtException {
        if (regressionOutput == null) {
            throw new IllegalStateException("ONNX model has no regression output.");
        }
        Object value = run(features, regressionOutput);
        if (!(value instanceof float[][] matrix) || matrix.length != 1 || matrix[0].length < 1) {
            throw new IllegalStateException("ONNX regression output must be a non-empty float matrix.");
        }
        return matrix[0][0];
    }

    public float probability(float[] features, int classIndex) throws OrtException {
        if (probabilityOutput == null) {
            throw new IllegalStateException("ONNX model has no probability output.");
        }
        Object value = run(features, probabilityOutput);
        if (!(value instanceof float[][] matrix) || matrix.length != 1
                || classIndex < 0 || classIndex >= matrix[0].length) {
            throw new IllegalArgumentException("ONNX class index is outside the probability output.");
        }
        return matrix[0][classIndex];
    }

    private Object run(float[] features, String outputName) throws OrtException {
        Objects.requireNonNull(features);
        if (features.length != featureCount) {
            throw new IllegalArgumentException("Expected " + featureCount + " features, got " + features.length + ".");
        }
        for (float feature : features) {
            if (!Float.isFinite(feature)) {
                throw new IllegalArgumentException("ONNX input features must be finite.");
            }
        }
        try (OnnxTensor tensor = OnnxTensor.createTensor(
                environment, FloatBuffer.wrap(features), new long[]{1, featureCount});
             OrtSession.Result result = session.run(Map.of(inputName, tensor))) {
            return result.get(outputName)
                    .orElseThrow(() -> new IllegalStateException("ONNX output is missing: " + outputName))
                    .getValue();
        }
    }

    @Override
    public void close() throws OrtException {
        session.close();
    }
}
