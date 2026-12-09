package icu.funkye.clever.llm;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static icu.funkye.clever.llm.OpenAiChatJson.JSON;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class LlmInstructionPolicyTest {
    @Test
    void validatesPersistedAndManagementValuesWithoutSilentlyAcceptingCorruption() {
        assertThat(LlmInstructionPolicy.Policy.fromStorage(null)).isEqualTo(LlmInstructionPolicy.Policy.DEFAULT);
        for (String invalid : List.of(
                "[]",
                "{}",
                "{\"targets\":null}",
                "{\"primary\":2,\"targets\":{}}",
                "{\"targets\":{\"backup\":\"unexpected\"}}")) {
            assertThatThrownBy(() -> LlmInstructionPolicy.Policy.fromStorage(invalid))
                    .isInstanceOf(IllegalArgumentException.class);
        }
        assertThatThrownBy(() -> LlmInstructionPolicy.read(JSON.nullNode(), LlmInstructionPolicy.LEGACY))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new LlmInstructionPolicy.Policy(
                        LlmInstructionPolicy.PRESERVE,
                        Map.of(
                                "one",
                                LlmInstructionPolicy.PRESERVE,
                                "two",
                                LlmInstructionPolicy.AS_USER,
                                "three",
                                LlmInstructionPolicy.PRESERVE)))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void retainsOnlyConfiguredSelectedTargetsAcrossRoutingChanges() {
        var policy = new LlmInstructionPolicy.Policy(
                LlmInstructionPolicy.PRESERVE,
                Map.of("selected", LlmInstructionPolicy.AS_USER, "removed", LlmInstructionPolicy.PRESERVE));
        var retained = policy.retain(
                List.of(new LlmRegistry.Target("selected", "model"), new LlmRegistry.Target("new", "model")));
        assertThat(retained.primary()).isEqualTo(LlmInstructionPolicy.PRESERVE);
        assertThat(retained.targets()).containsExactlyEntriesOf(Map.of("selected", LlmInstructionPolicy.AS_USER));
        assertThat(LlmInstructionPolicy.Policy.fromStorage(retained.toStorage()))
                .isEqualTo(retained);
        assertThat(retained.select(1, "new")).isEqualTo(LlmInstructionPolicy.LEGACY);
    }
}
