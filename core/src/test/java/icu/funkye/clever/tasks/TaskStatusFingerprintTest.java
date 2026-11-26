package icu.funkye.clever.tasks;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class TaskStatusFingerprintTest {
    @Test
    void terminalFingerprintUsesPersistedStatePrefix() {
        assertThat(TaskStatusFingerprint.terminalFingerprint("T:abc")).isTrue();
        assertThat(TaskStatusFingerprint.terminalFingerprint("A:abc")).isFalse();
        assertThat(TaskStatusFingerprint.terminalFingerprint(null)).isFalse();
    }

    private static final ObjectMapper JSON =
            JsonMapper.builderWithJackson2Defaults().build();

    @Test
    void persistedTerminalTaskCannotRegressToActiveStatus() {
        assertThatThrownBy(() -> TaskStatusFingerprint.requireNoTerminalRegression("T:abc", "working"))
                .isInstanceOf(icu.funkye.clever.mcp.McpServiceException.class)
                .hasMessageContaining("regressed");
        assertThatThrownBy(() -> TaskStatusFingerprint.requireNoTerminalRegression("T:abc", "input_required"))
                .isInstanceOf(icu.funkye.clever.mcp.McpServiceException.class);

        assertThatCode(() -> TaskStatusFingerprint.requireNoTerminalRegression("T:abc", "completed"))
                .doesNotThrowAnyException();
        assertThatCode(() -> TaskStatusFingerprint.requireNoTerminalRegression("A:abc", "working"))
                .doesNotThrowAnyException();
    }

    @Test
    void transportMetadataDoesNotChangeTaskStateFingerprint() throws Exception {
        JsonNode a = JSON.readTree(
                """
                {"taskId":"t1","status":"working","resultType":"task","_meta":{"trace":"one"}}
                """);
        JsonNode b = JSON.readTree(
                """
                {"_meta":{"trace":"two"},"status":"working","taskId":"t1","resultType":"complete"}
                """);
        assertThat(TaskStatusFingerprint.of(a)).isEqualTo(TaskStatusFingerprint.of(b));
        assertThat(TaskStatusFingerprint.of(a)).startsWith("A:");
    }

    @Test
    void nestedMetadataRemainsPartOfTaskState() throws Exception {
        JsonNode a = JSON.readTree(
                """
                {
                  "taskId":"t1",
                  "status":"input_required",
                  "_meta":{"trace":"transport-a"},
                  "inputRequests":{
                    "confirm":{
                      "method":"elicitation/create",
                      "params":{
                        "message":"continue?",
                        "_meta":{"challenge":"one"}
                      }
                    }
                  }
                }
                """);
        JsonNode sameStateDifferentEnvelope = JSON.readTree(
                """
                {
                  "taskId":"t1",
                  "status":"input_required",
                  "_meta":{"trace":"transport-b"},
                  "inputRequests":{
                    "confirm":{
                      "method":"elicitation/create",
                      "params":{
                        "message":"continue?",
                        "_meta":{"challenge":"one"}
                      }
                    }
                  }
                }
                """);
        JsonNode changedNestedMetadata = JSON.readTree(
                """
                {
                  "taskId":"t1",
                  "status":"input_required",
                  "_meta":{"trace":"transport-b"},
                  "inputRequests":{
                    "confirm":{
                      "method":"elicitation/create",
                      "params":{
                        "message":"continue?",
                        "_meta":{"challenge":"two"}
                      }
                    }
                  }
                }
                """);

        assertThat(TaskStatusFingerprint.of(a)).isEqualTo(TaskStatusFingerprint.of(sameStateDifferentEnvelope));
        assertThat(TaskStatusFingerprint.of(a)).isNotEqualTo(TaskStatusFingerprint.of(changedNestedMetadata));
    }

    @Test
    void streamingHashMatchesPreviouslyPersistedCanonicalBytes() throws Exception {
        JsonNode task = JSON.readTree(
                """
                {
                  "taskId":"abc",
                  "resultType":"complete",
                  "_meta":{"trace":"transport-only"},
                  "status":"input_required",
                  "inputRequests":{
                    "confirm":{
                      "params":{"_meta":{"vendor/state":"ok"}},
                      "method":"roots/list"
                    }
                  }
                }
                """);
        String canonical =
                """
                {"inputRequests":{"confirm":{"method":"roots/list","params":{"_meta":{"vendor/state":"ok"}}}},"status":"input_required","taskId":"abc"}
                """
                        .trim();
        String oldFingerprint = "A:"
                + HexFormat.of()
                        .formatHex(MessageDigest.getInstance("SHA-256")
                                .digest(canonical.getBytes(StandardCharsets.UTF_8)));

        // The streaming implementation must produce exactly the same hash as
        // existing JDBC rows; a hash change would replay cross-replica notifications.
        assertThat(TaskStatusFingerprint.of(task)).isEqualTo(oldFingerprint);
    }

    @Test
    void largeResultFingerprintRemainsStableAcrossObjectOrderAndEnvelopeChanges() throws Exception {
        String payload = "large result: ".repeat(80_000);
        ObjectNode resultA = JSON.createObjectNode();
        resultA.put("type", "text");
        resultA.put("text", payload);
        ObjectNode resultB = JSON.createObjectNode();
        resultB.put("text", payload);
        resultB.put("type", "text");

        ObjectNode a = JSON.createObjectNode();
        a.put("taskId", "t1");
        a.put("status", "completed");
        a.put("resultType", "complete");
        a.putObject("_meta").put("trace", "replica-a");
        a.putObject("result").putArray("content").add(resultA);

        ObjectNode b = JSON.createObjectNode();
        b.putObject("result").putArray("content").add(resultB);
        b.put("status", "completed");
        b.put("taskId", "t1");
        b.put("resultType", "task");
        b.putObject("_meta").put("trace", "replica-b");
        assertThat(TaskStatusFingerprint.of(a))
                .isEqualTo(TaskStatusFingerprint.of(b))
                .startsWith("T:");

        ((ObjectNode) b.path("result").path("content").get(0)).put("text", payload + "changed");
        assertThat(TaskStatusFingerprint.of(a)).isNotEqualTo(TaskStatusFingerprint.of(b));
    }

    @Test
    void terminalStateAndStatusChangesAreVisible() throws Exception {
        JsonNode working = JSON.readTree("{\"taskId\":\"t1\",\"status\":\"working\"}");
        JsonNode completed = JSON.readTree("{\"taskId\":\"t1\",\"status\":\"completed\"}");
        assertThat(TaskStatusFingerprint.of(working)).isNotEqualTo(TaskStatusFingerprint.of(completed));
        assertThat(TaskStatusFingerprint.of(completed)).startsWith("T:");
        assertThat(TaskStatusFingerprint.terminal("failed")).isTrue();
        assertThat(TaskStatusFingerprint.terminal("cancelled")).isTrue();
    }
}
