package icu.funkye.clever.localcatalog;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class JqFilterGuardTest {
    @Test
    void rejectsEnvironmentIoModuleAndDebugBuiltins() {
        for (String token : new String[] {
            "env",
            "$ENV",
            "input",
            "inputs",
            "input_filename",
            "input_line_number",
            "$__loc__",
            "debug",
            "stderr",
            "include",
            "import",
            "modulemeta"
        }) {
            assertThatThrownBy(() -> JqFilterGuard.validate(token))
                    .as(token)
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("disabled builtin");
        }
    }

    @Test
    void allowsFieldNamesStringLiteralsAndCommentsButScansInterpolation() {
        assertThatCode(() ->
                        JqFilterGuard.validate(".env | .input | {value: \"env input import\"} # env input\n | .safe"))
                .doesNotThrowAnyException();
        assertThatThrownBy(() -> JqFilterGuard.validate("\"value \\(env)\""))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("disabled builtin");
    }

    @Test
    void rejectsOversizedProgramsBeforeCompilation() {
        assertThatThrownBy(() -> JqFilterGuard.validate(".".repeat(JqFilterGuard.MAX_PROGRAM_CHARS + 1)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("maximum program length");
    }
}
