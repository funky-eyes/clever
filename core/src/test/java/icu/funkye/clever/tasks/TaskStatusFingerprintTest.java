package icu.funkye.clever.tasks;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

class TaskStatusFingerprintTest {
    @Test
    void terminalFingerprintUsesPersistedStatePrefix() {
        assertThat(TaskStatusFingerprint.terminalFingerprint("T:abc")).isTrue();
        assertThat(TaskStatusFingerprint.terminalFingerprint("A:abc")).isFalse();
        assertThat(TaskStatusFingerprint.terminalFingerprint(null)).isFalse();
    }

    private static final ObjectMapper JSON = new ObjectMapper();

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
        JsonNode a = JSON.readTree("""
                {"taskId":"t1","status":"working","resultType":"task","_meta":{"trace":"one"}}
                """);
        JsonNode b = JSON.readTree("""
                {"_meta":{"trace":"two"},"status":"working","taskId":"t1","resultType":"complete"}
                """);
        assertThat(TaskStatusFingerprint.of(a)).isEqualTo(TaskStatusFingerprint.of(b));
        assertThat(TaskStatusFingerprint.of(a)).startsWith("A:");
    }

    @Test
    void nestedMetadataRemainsPartOfTaskState() throws Exception {
        JsonNode a = JSON.readTree("""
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
        JsonNode sameStateDifferentEnvelope = JSON.readTree("""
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
        JsonNode changedNestedMetadata = JSON.readTree("""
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

        assertThat(TaskStatusFingerprint.of(a))
                .isEqualTo(TaskStatusFingerprint.of(sameStateDifferentEnvelope));
        assertThat(TaskStatusFingerprint.of(a))
                .isNotEqualTo(TaskStatusFingerprint.of(changedNestedMetadata));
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
