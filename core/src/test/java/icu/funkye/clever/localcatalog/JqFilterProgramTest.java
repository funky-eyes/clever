package icu.funkye.clever.localcatalog;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class JqFilterProgramTest {
    @Test
    void validatesJq16AndPreservesLegacyIdentityAlias() {
        assertThat(JqFilterProgram.validateForStorage(null)).isNull();
        assertThat(JqFilterProgram.validateForStorage("   ")).isNull();
        assertThat(JqFilterProgram.validateForStorage(" $ ")).isEqualTo("$");
        assertThat(JqFilterProgram.validateForStorage(" .items[] | select(.active) | .id "))
                .isEqualTo(".items[] | select(.active) | .id");
        assertThat(JqFilterProgram.validateForStorage(".name | test(\"^a\"; \"i\")"))
                .isEqualTo(".name | test(\"^a\"; \"i\")");
    }

    @Test
    void rejectsInvalidOrDangerousProgramsBeforePersistence() {
        assertThatThrownBy(() -> JqFilterProgram.validateForStorage(".["))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("valid jq 1.6");
        assertThatThrownBy(() -> JqFilterProgram.validateForStorage("env | keys"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("disabled builtin");
    }
}
