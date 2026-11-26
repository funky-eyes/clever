package icu.funkye.clever.plugins;

import tools.jackson.core.JsonGenerator;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.util.ArrayDeque;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Iterator;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Tool Preview-specific argument/response budget, independent of live Tool
 * invocation. Uses iterative traversal before copying or validating untrusted
 * preview transformations; serializes HTTP JSON into an exact byte-limited
 * output stream instead of constructing an unbounded String.
 */
public final class ToolPreviewOutputBudget {
    public static final int MAX_RESPONSE_BYTES = 8 * 1024 * 1024;
    public static final int MAX_JSON_NODES = 20_000;
    public static final int MAX_JSON_DEPTH = 96;
    private static final ObjectMapper JSON =
            JsonMapper.builderWithJackson2Defaults().build();

    private ToolPreviewOutputBudget() {}

    /** No data-bearing message or partial response escapes when a budget is exceeded. */
    public static final class Exceeded extends RuntimeException {
        public Exceeded() {
            super("Tool preview output exceeds budget");
        }
    }

    /**
     * Iterative path-aware walk. Limits breadth and nesting and catches cyclic
     * plugin-created JsonNode graphs before any deepCopy or recursive writer.
     */
    public static void check(JsonNode value) {
        if (value == null) return;
        ArrayDeque<Frame> stack = new ArrayDeque<>();
        Set<JsonNode> path = Collections.newSetFromMap(new IdentityHashMap<>());
        stack.push(new Frame(value, 0, false));
        int visited = 0;
        long minimumSerializedBytes = 0L;
        while (!stack.isEmpty()) {
            Frame frame = stack.pop();
            JsonNode node = frame.node();
            if (frame.exit()) {
                path.remove(node);
                continue;
            }
            if (++visited > MAX_JSON_NODES || frame.depth() > MAX_JSON_DEPTH) throw new Exceeded();
            // Every character consumes at least one byte in UTF-8 JSON. The
            // exact escaped byte count is enforced again during serialization.
            if (node.isTextual()) minimumSerializedBytes += node.textValue().length();
            if (minimumSerializedBytes > MAX_RESPONSE_BYTES) throw new Exceeded();
            if (!node.isContainer()) continue;
            if (!path.add(node)) throw new Exceeded();
            if (node.size() > MAX_JSON_NODES - visited) throw new Exceeded();
            stack.push(new Frame(node, frame.depth(), true));
            if (node.isArray()) {
                for (JsonNode child : node) stack.push(new Frame(child, frame.depth() + 1, false));
            } else {
                Iterator<Map.Entry<String, JsonNode>> fields = node.properties().iterator();
                while (fields.hasNext()) {
                    Map.Entry<String, JsonNode> field = fields.next();
                    minimumSerializedBytes += field.getKey().length();
                    if (minimumSerializedBytes > MAX_RESPONSE_BYTES) throw new Exceeded();
                    stack.push(new Frame(field.getValue(), frame.depth() + 1, false));
                }
            }
        }
    }

    /** Exactly cap encoded UTF-8 bytes, including JSON quotes/escapes and metadata. */
    public static byte[] encodeResponse(JsonNode value) throws IOException {
        Objects.requireNonNull(value, "preview response");
        check(value);
        CappedOutput output = new CappedOutput();
        try (JsonGenerator generator = JSON.tokenStreamFactory().createGenerator(output)) {
            JSON.writeTree(generator, value);
        } catch (tools.jackson.core.JacksonException failed) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/plugins/ToolPreviewOutputBudget.java:89", failed);
            if (output.exceeded) throw new Exceeded();
            throw new IOException(failed);
        }
        return output.bytes.toByteArray();
    }

    private record Frame(JsonNode node, int depth, boolean exit) {}

    private static final class CappedOutput extends OutputStream {
        private final ByteArrayOutputStream bytes = new ByteArrayOutputStream(8192);
        private boolean exceeded;

        @Override
        public void write(int value) throws IOException {
            if (bytes.size() >= MAX_RESPONSE_BYTES) {
                exceeded = true;
                throw new IOException("preview byte limit");
            }
            bytes.write(value);
        }

        @Override
        public void write(byte[] bytes, int offset, int length) throws IOException {
            Objects.checkFromIndexSize(offset, length, bytes.length);
            if (length > MAX_RESPONSE_BYTES - this.bytes.size()) {
                exceeded = true;
                throw new IOException("preview byte limit");
            }
            this.bytes.write(bytes, offset, length);
        }
    }
}
