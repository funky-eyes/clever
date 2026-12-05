package icu.funkye.clever.audit;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class DataPlaneAuditSettingsTest {
    @Test
    void retrySettingsHaveBoundedDefaultsAndValidateOverrides() {
        assertThat(DataPlaneAuditSettings.from(java.util.Map.of()))
                .isEqualTo(new DataPlaneAuditSettings(false, 10_000, 3, 1_000));
        assertThat(DataPlaneAuditSettings.from(java.util.Map.of(
                        "CLEVER_DATA_PLANE_AUDIT_ENABLED", "true",
                        "CLEVER_DATA_PLANE_AUDIT_QUEUE_CAPACITY", "7",
                        "CLEVER_DATA_PLANE_AUDIT_MAX_RETRIES", "0",
                        "CLEVER_DATA_PLANE_AUDIT_RETRY_INTERVAL_MS", "25")))
                .isEqualTo(new DataPlaneAuditSettings(true, 7, 0, 25));
        for (var entry : java.util.Map.of(
                        "CLEVER_DATA_PLANE_AUDIT_QUEUE_CAPACITY", "0",
                        "CLEVER_DATA_PLANE_AUDIT_MAX_RETRIES", "-1",
                        "CLEVER_DATA_PLANE_AUDIT_RETRY_INTERVAL_MS", "0")
                .entrySet()) {
            assertThatThrownBy(() -> DataPlaneAuditSettings.from(java.util.Map.of(entry.getKey(), entry.getValue())))
                    .isInstanceOf(IllegalArgumentException.class);
        }
        assertThatThrownBy(() ->
                        DataPlaneAuditSettings.from(java.util.Map.of("CLEVER_DATA_PLANE_AUDIT_MAX_RETRIES", "bad")))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void rejectsTyposInsteadOfSilentlyTurningOffDurableAuditing() {
        assertThat(DataPlaneAuditSettings.parseBooleanSetting("CLEVER_DATA_PLANE_AUDIT_ENABLED", null, false))
                .isFalse();
        assertThat(DataPlaneAuditSettings.parseBooleanSetting("CLEVER_DATA_PLANE_AUDIT_ENABLED", " TrUe ", false))
                .isTrue();
        assertThat(DataPlaneAuditSettings.parseBooleanSetting("CLEVER_DATA_PLANE_AUDIT_ENABLED", "false", true))
                .isFalse();
        for (String typo : new String[] {"treu", "yes", "0", "FALSEE"}) {
            assertThatThrownBy(() ->
                            DataPlaneAuditSettings.parseBooleanSetting("CLEVER_DATA_PLANE_AUDIT_ENABLED", typo, false))
                    .as(typo)
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessage("CLEVER_DATA_PLANE_AUDIT_ENABLED must be true or false");
        }
    }
}
