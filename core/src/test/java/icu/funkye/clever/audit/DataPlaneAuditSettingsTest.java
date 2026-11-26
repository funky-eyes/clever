package icu.funkye.clever.audit;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class DataPlaneAuditSettingsTest {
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
