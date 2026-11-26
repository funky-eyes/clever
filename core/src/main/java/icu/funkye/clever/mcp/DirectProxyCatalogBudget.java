package icu.funkye.clever.mcp;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.Deque;

/**
 * Per-request resource limit for refreshless Direct Proxy Tool discovery.
 *
 * <p>Limits apply across all pages and include hidden Tools. Count the actual
 * serialized UTF-8 bytes, including JSON escapes, without allocating an
 * unbounded intermediate String or byte array. The transport's per-response
 * limit still applies independently to each upstream page.</p>
 */
final class DirectProxyCatalogBudget {
    static final int MAX_JSON_BYTES = 8 * 1024 * 1024;
    static final int MAX_JSON_NODES = 100_000;
    static final int MAX_JSON_DEPTH = 96;
    static final int MAX_CURSOR_BYTES = 2_048;
    private static final ObjectMapper JSON =
            JsonMapper.builderWithJackson2Defaults().build();

    private final int maxBytes;
    private final int maxNodes;
    private final int maxDepth;
    private int bytes = 2; // Opening and closing array brackets.
    private int nodes;
    private int tools;

    DirectProxyCatalogBudget() {
        this(MAX_JSON_BYTES, MAX_JSON_NODES, MAX_JSON_DEPTH);
    }

    DirectProxyCatalogBudget(int maxBytes, int maxNodes, int maxDepth) {
        if (maxBytes < 2 || maxNodes < 1 || maxDepth < 1) {
            throw new IllegalArgumentException("Invalid Direct Proxy catalog limits");
        }
        this.maxBytes = maxBytes;
        this.maxNodes = maxNodes;
        this.maxDepth = maxDepth;
    }

    void include(JsonNode tool) throws McpServiceException {
        // Iterative walk avoids call-stack overflow and bounds even cyclic
        // in-memory trees used by integration tests. Upstream JSON is acyclic.
        Deque<Frame> queue = new ArrayDeque<>();
        queue.push(new Frame(tool, 1));
        while (!queue.isEmpty()) {
            Frame frame = queue.pop();
            if (++nodes > maxNodes || frame.depth() > maxDepth) {
                throw limit("complexity");
            }
            if (frame.node() != null && frame.node().isContainer()) {
                for (JsonNode child : frame.node()) {
                    queue.push(new Frame(child, frame.depth() + 1));
                }
            }
        }
        int separator = tools == 0 ? 0 : 1;
        int remaining = maxBytes - bytes - separator;
        if (remaining <= 0) throw limit("size");
        Counter sink = new Counter(remaining);
        try {
            JSON.writeValue(sink, tool);
        } catch (RuntimeException failed) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/mcp/DirectProxyCatalogBudget.java:71", failed);
            if (sink.exceeded()) throw limit("size");
            throw new McpServiceException(-32603, "Invalid direct-proxy Tool descriptor");
        }
        bytes += separator + sink.count();
        tools++;
    }

    static String cursor(JsonNode value) throws McpServiceException {
        if (value == null || !value.isTextual()) {
            throw new McpServiceException(-32603, "Invalid direct-proxy Tool cursor");
        }
        String text = value.asText();
        if (text.isBlank()
                || text.length() > MAX_CURSOR_BYTES
                || text.getBytes(StandardCharsets.UTF_8).length > MAX_CURSOR_BYTES) {
            throw new McpServiceException(-32603, "Invalid direct-proxy Tool cursor");
        }
        return text;
    }

    private static McpServiceException limit(String kind) {
        return new McpServiceException(-32001, "Direct-proxy Tool catalog exceeds per-request " + kind + " limit");
    }

    private record Frame(JsonNode node, int depth) {}

    private static final class Counter extends OutputStream {
        private final int capacity;
        private int count;
        private boolean exceeded;

        Counter(int capacity) {
            this.capacity = capacity;
        }

        @Override
        public void write(int value) throws IOException {
            add(1);
        }

        @Override
        public void write(byte[] value, int start, int length) throws IOException {
            java.util.Objects.checkFromIndexSize(start, length, value.length);
            add(length);
        }

        private void add(int length) throws IOException {
            if (length > capacity - count) {
                exceeded = true;
                throw new IOException("Direct Proxy catalog budget exceeded");
            }
            count += length;
        }

        int count() {
            return count;
        }

        boolean exceeded() {
            return exceeded;
        }
    }
}
