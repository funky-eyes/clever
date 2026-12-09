package icu.funkye.clever.audit;

import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ManagementAuditSettingsTest {
    @Test
    void readsAreOptInAndInvalidValuesFailClosedAtStartup() {
        assertThat(ManagementAuditSettings.from(Map.of()).readsEnabled()).isFalse();
        assertThat(ManagementAuditSettings.from(Map.of("CLEVER_MANAGEMENT_AUDIT_READS_ENABLED", " true "))
                        .readsEnabled())
                .isTrue();
        assertThatThrownBy(() -> ManagementAuditSettings.from(Map.of("CLEVER_MANAGEMENT_AUDIT_READS_ENABLED", "yes")))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
