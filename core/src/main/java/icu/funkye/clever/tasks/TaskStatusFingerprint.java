package icu.funkye.clever.tasks;

import com.fasterxml.jackson.databind.JsonNode;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HexFormat;
import java.util.List;

/** Stable task-state fingerprint used to suppress duplicate poll notifications across replicas. */
public final class TaskStatusFingerprint {
    private TaskStatusFingerprint() {}

    public static String of(JsonNode task) {
        String prefix = terminal(task.path("status").asText()) ? "T:" : "A:";
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(canonical(task, true).getBytes(StandardCharsets.UTF_8));
            return prefix + HexFormat.of().formatHex(digest);
        } catch (Exception e) {
            throw new IllegalStateException("Unable to fingerprint task state", e);
        }
    }

    public static boolean terminal(String status) {
        return "completed".equals(status) || "failed".equals(status) || "cancelled".equals(status);
    }

    public static boolean terminalFingerprint(String fingerprint) {
        return fingerprint != null && fingerprint.startsWith("T:");
    }

    public static void requireNoTerminalRegression(String persistedFingerprint, String observedStatus)
            throws icu.funkye.clever.mcp.McpServiceException {
        if (terminalFingerprint(persistedFingerprint) && !terminal(observedStatus)) {
            throw new icu.funkye.clever.mcp.McpServiceException(
                    -32603, "Upstream task regressed from a persisted terminal status");
        }
    }

    private static String canonical(JsonNode node, boolean taskRoot) {
        if (node == null || node.isNull()) return "null";
        if (node.isObject()) {
            List<String> names = new ArrayList<>();
            node.fieldNames().forEachRemaining(names::add);
            Collections.sort(names);
            StringBuilder out = new StringBuilder("{");
            boolean first = true;
            for (String name : names) {
                // resultType and Result._meta describe the transport envelope of the task snapshot itself.
                // Nested fields with the same names belong to the underlying result/input request and are task state.
                if (taskRoot && ("resultType".equals(name) || "_meta".equals(name))) continue;
                if (!first) out.append(',');
                first = false;
                out.append(quote(name)).append(':').append(canonical(node.get(name), false));
            }
            return out.append('}').toString();
        }
        if (node.isArray()) {
            StringBuilder out = new StringBuilder("[");
            for (int i = 0; i < node.size(); i++) {
                if (i != 0) out.append(',');
                out.append(canonical(node.get(i), false));
            }
            return out.append(']').toString();
        }
        return node.toString();
    }

    private static String quote(String value) {
        StringBuilder out = new StringBuilder("\"");
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            switch (c) {
                case '\\' -> out.append("\\\\");
                case '"' -> out.append("\\\"");
                case '\b' -> out.append("\\b");
                case '\f' -> out.append("\\f");
                case '\n' -> out.append("\\n");
                case '\r' -> out.append("\\r");
                case '\t' -> out.append("\\t");
                default -> {
                    if (c < 0x20) out.append(String.format("\\u%04x", (int) c));
                    else out.append(c);
                }
            }
        }
        return out.append('"').toString();
    }
}
