package icu.funkye.clever.tasks;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

class TaskStatusFingerprintTest {
    private static final ObjectMapper JSON = new ObjectMapper();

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
    void terminalStateAndStatusChangesAreVisible() throws Exception {
        JsonNode working = JSON.readTree("{\"taskId\":\"t1\",\"status\":\"working\"}");
        JsonNode completed = JSON.readTree("{\"taskId\":\"t1\",\"status\":\"completed\"}");
        assertThat(TaskStatusFingerprint.of(working)).isNotEqualTo(TaskStatusFingerprint.of(completed));
        assertThat(TaskStatusFingerprint.of(completed)).startsWith("T:");
        assertThat(TaskStatusFingerprint.terminal("failed")).isTrue();
        assertThat(TaskStatusFingerprint.terminal("cancelled")).isTrue();
    }
}
