package icu.funkye.clever.localcatalog;

import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class JqFilterSettingsTest {
    @Test
    void defaultsToNoConcurrencyLimitAndAcceptsOverrides() {
        JqFilterSettings defaults = JqFilterSettings.from(Map.of());
        assertThat(defaults.timeout().toMillis()).isEqualTo(2000);
        assertThat(defaults.workers()).isZero();
        assertThat(defaults.maxOutputBytes()).isEqualTo(4 * 1024 * 1024);

        Map<String, String> env = new HashMap<>();
        env.put("CLEVER_JQ_FILTER_TIMEOUT_MS", "750");
        env.put("CLEVER_JQ_FILTER_WORKERS", "4");
        env.put("CLEVER_JQ_FILTER_MAX_OUTPUT_BYTES", "8192");
        JqFilterSettings configured = JqFilterSettings.from(env);
        assertThat(configured.timeout().toMillis()).isEqualTo(750);
        assertThat(configured.workers()).isEqualTo(4);
        assertThat(configured.maxOutputBytes()).isEqualTo(8192);
    }

    @Test
    void rejectsInvalidSettings() {
        assertThatThrownBy(() -> JqFilterSettings.from(Map.of("CLEVER_JQ_FILTER_TIMEOUT_MS", "0")))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> JqFilterSettings.from(Map.of("CLEVER_JQ_FILTER_WORKERS", "33")))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> JqFilterSettings.from(Map.of("CLEVER_JQ_FILTER_WORKERS", "-1")))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> JqFilterSettings.from(Map.of("CLEVER_JQ_FILTER_MAX_OUTPUT_BYTES", "999")))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
