package icu.funkye.clever.tasks;

import tools.jackson.databind.JsonNode;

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
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            // Stream the original canonical UTF-8 bytes directly into SHA-256.
            // Do not materialize an additional copy of potentially large Tool results.
            appendCanonical(digest, task, true);
            return prefix + HexFormat.of().formatHex(digest.digest());
        } catch (Exception e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/tasks/TaskStatusFingerprint.java:24", e);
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

    private static final byte[] JSON_NULL = "null".getBytes(StandardCharsets.UTF_8);
    private static final byte[] OBJECT_OPEN = "{".getBytes(StandardCharsets.UTF_8);
    private static final byte[] OBJECT_CLOSE = "}".getBytes(StandardCharsets.UTF_8);
    private static final byte[] ARRAY_OPEN = "[".getBytes(StandardCharsets.UTF_8);
    private static final byte[] ARRAY_CLOSE = "]".getBytes(StandardCharsets.UTF_8);
    private static final byte[] COMMA = ",".getBytes(StandardCharsets.UTF_8);
    private static final byte[] COLON = ":".getBytes(StandardCharsets.UTF_8);

    private static void appendCanonical(MessageDigest digest, JsonNode node, boolean taskRoot) {
        if (node == null || node.isNull()) {
            digest.update(JSON_NULL);
            return;
        }
        if (node.isObject()) {
            List<String> names = new ArrayList<>();
            node.propertyNames().iterator().forEachRemaining(names::add);
            Collections.sort(names);
            digest.update(OBJECT_OPEN);
            boolean first = true;
            for (String name : names) {
                // Ignore only Task envelope metadata, never nested result metadata.
                // Changing the canonical byte contract would cause duplicate events
                // for fingerprints already persisted by older replicas.
                if (taskRoot && ("resultType".equals(name) || "_meta".equals(name))) continue;
                if (!first) digest.update(COMMA);
                first = false;
                appendUtf8(digest, quote(name));
                digest.update(COLON);
                appendCanonical(digest, node.get(name), false);
            }
            digest.update(OBJECT_CLOSE);
            return;
        }
        if (node.isArray()) {
            digest.update(ARRAY_OPEN);
            for (int i = 0; i < node.size(); i++) {
                if (i != 0) digest.update(COMMA);
                appendCanonical(digest, node.get(i), false);
            }
            digest.update(ARRAY_CLOSE);
            return;
        }
        appendUtf8(digest, node.toString());
    }

    private static void appendUtf8(MessageDigest digest, String value) {
        digest.update(value.getBytes(StandardCharsets.UTF_8));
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
