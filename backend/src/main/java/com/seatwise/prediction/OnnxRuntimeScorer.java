package com.seatwise.prediction;

import ai.onnxruntime.OnnxTensor;
import ai.onnxruntime.OrtEnvironment;
import ai.onnxruntime.OrtException;
import ai.onnxruntime.OrtSession;
import ai.onnxruntime.TensorInfo;
import java.io.IOException;
import java.lang.reflect.Array;
import java.nio.FloatBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;

/** Runs one or more named float input heads through an exported ONNX model. */
public final class OnnxRuntimeScorer implements AutoCloseable {

    private final OrtEnvironment environment;
    private final OrtSession session;
    private final Map<String, InputSpec> inputs = new LinkedHashMap<>();
    private final String regressionOutput;
    private final String probabilityOutput;
    private final int featureCount;
    private final String singleInputName;

    /** Input head name and declared [batch, ...] shape. */
    public record InputSpec(String name, long[] shape) {
        public int elementCount() {
            long count = 1;
            for (int index = 1; index < shape.length; index++) {
                count *= shape[index];
            }
            return Math.toIntExact(count);
        }
    }

    public OnnxRuntimeScorer(Path modelPath) throws IOException, OrtException {
        Objects.requireNonNull(modelPath);
        if (!Files.isRegularFile(modelPath)) {
            throw new IOException("ONNX model file does not exist: " + modelPath);
        }
        environment = OrtEnvironment.getEnvironment();
        try (OrtSession.SessionOptions options = new OrtSession.SessionOptions()) {
            session = environment.createSession(modelPath.toString(), options);
        }
        for (Map.Entry<String, ai.onnxruntime.NodeInfo> entry : session.getInputInfo().entrySet()) {
            if (!(entry.getValue().getInfo() instanceof TensorInfo tensorInfo)) {
                session.close();
                throw new IllegalArgumentException("ONNX model input must be a tensor.");
            }
            long[] shape = tensorInfo.getShape().clone();
            if (shape.length < 1 || shape[0] < 1 && shape[0] != -1) {
                session.close();
                throw new IllegalArgumentException(
                        "ONNX model input must start with a batch dimension.");
            }
            if (shape.length > 1) {
                for (int index = 1; index < shape.length; index++) {
                    if (shape[index] < 1 || shape[index] > Integer.MAX_VALUE) {
                        session.close();
                        throw new IllegalArgumentException(
                                "ONNX input head dimensions must be fixed.");
                    }
                }
            }
            inputs.put(entry.getKey(), new InputSpec(entry.getKey(), shape));
        }
        if (inputs.isEmpty()) {
            session.close();
            throw new IllegalArgumentException("ONNX model has no inputs.");
        }
        singleInputName = inputs.size() == 1 ? inputs.keySet().iterator().next() : null;
        featureCount = inputs.size() == 1 && inputs.get(singleInputName).shape().length == 2
                ? inputs.get(singleInputName).elementCount() : -1;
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

    /** Legacy single-feature-vector API used by the original regression probe models. */
    public float score(float[] features) throws OrtException {
        if (regressionOutput == null) {
            throw new IllegalStateException("ONNX model has no regression output.");
        }
        if (featureCount < 0) {
            throw new IllegalStateException("ONNX model is not a single {batch, features} model.");
        }
        float[] output = run(regressionOutput, Map.of(singleInputName, features));
        if (output.length < 1) {
            throw new IllegalStateException("ONNX regression output must not be empty.");
        }
        return output[0];
    }

    /** Legacy single-feature-vector probability API. */
    public float probability(float[] features, int classIndex) throws OrtException {
        if (probabilityOutput == null || featureCount < 0) {
            throw new IllegalStateException("ONNX model has no single-input probability output.");
        }
        return probability(Map.of(singleInputName, features), classIndex);
    }

    public float probability(Map<String, float[]> values, int classIndex) throws OrtException {
        if (probabilityOutput == null) {
            throw new IllegalStateException("ONNX model has no probability output.");
        }
        float[] output = run(probabilityOutput, values);
        if (classIndex < 0 || classIndex >= output.length) {
            throw new IllegalArgumentException("ONNX class index is outside the probability output.");
        }
        return output[classIndex];
    }

    /** Runs a batch-of-one call over named input heads and returns a flattened output. */
    public float[] run(String outputName, Map<String, float[]> values) throws OrtException {
        Objects.requireNonNull(outputName);
        Objects.requireNonNull(values);
        if (!session.getOutputNames().contains(outputName)) {
            throw new IllegalArgumentException("ONNX output is missing: " + outputName);
        }
        Map<String, OnnxTensor> tensors = new LinkedHashMap<>();
        try {
            for (InputSpec spec : inputs.values()) {
                float[] features = values.get(spec.name());
                if (features == null) {
                    throw new IllegalArgumentException("Missing ONNX input head: " + spec.name());
                }
                int expected = spec.elementCount();
                if (features.length != expected) {
                    throw new IllegalArgumentException("Expected " + expected + " values for "
                            + spec.name() + ", got " + features.length + ".");
                }
                for (float feature : features) {
                    if (!Float.isFinite(feature)) {
                        throw new IllegalArgumentException("ONNX input values must be finite.");
                    }
                }
                long[] shape = spec.shape().clone();
                shape[0] = 1;
                tensors.put(spec.name(), OnnxTensor.createTensor(
                        environment, FloatBuffer.wrap(features), shape));
            }
            try (OrtSession.Result result = session.run(tensors)) {
                Object value = result.get(outputName)
                        .orElseThrow(() -> new IllegalStateException(
                                "ONNX output is missing: " + outputName))
                        .getValue();
                List<Float> flattened = new ArrayList<>();
                flatten(value, flattened);
                float[] output = new float[flattened.size()];
                for (int index = 0; index < output.length; index++) {
                    output[index] = flattened.get(index);
                }
                return output;
            }
        } finally {
            for (OnnxTensor tensor : tensors.values()) {
                tensor.close();
            }
        }
    }

    private static void flatten(Object value, List<Float> output) {
        if (value == null) {
            return;
        }
        if (!value.getClass().isArray()) {
            if (!(value instanceof Number number)) {
                throw new IllegalArgumentException("ONNX output must be numeric.");
            }
            output.add(number.floatValue());
            return;
        }
        int length = Array.getLength(value);
        for (int index = 0; index < length; index++) {
            flatten(Array.get(value, index), output);
        }
    }

    @Override
    public void close() throws OrtException {
        session.close();
    }
}
