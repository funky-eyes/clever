package icu.funkye.clever.audit;

import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class AuditRetentionSettingsTest {
    @Test
    void retentionIsDisabledUnlessTheRetentionWindowIsExplicitlyConfigured() {
        AuditRetentionSettings settings =
                AuditRetentionSettings.from(Map.of("CLEVER_AUDIT_RETENTION_BATCH_SIZE", "not-an-integer"));

        assertThat(settings.enabled()).isFalse();
        assertThat(settings.retention()).isZero();
    }

    @Test
    void parsesAnExplicitBoundedRetentionPolicy() {
        AuditRetentionSettings settings = AuditRetentionSettings.from(Map.of(
                "CLEVER_AUDIT_RETENTION_DAYS", "90",
                "CLEVER_AUDIT_RETENTION_INTERVAL_SECONDS", "60",
                "CLEVER_AUDIT_RETENTION_BATCH_SIZE", "250",
                "CLEVER_AUDIT_RETENTION_MAX_BATCHES", "8",
                "CLEVER_AUDIT_RETENTION_REQUIRED_ARCHIVE_DESTINATION", " compliance-primary "));

        assertThat(settings.enabled()).isTrue();
        assertThat(settings.retention()).isEqualTo(Duration.ofDays(90));
        assertThat(settings.interval()).isEqualTo(Duration.ofMinutes(1));
        assertThat(settings.batchSize()).isEqualTo(250);
        assertThat(settings.maxBatchesPerRun()).isEqualTo(8);
        assertThat(settings.requiredArchiveDestination()).isEqualTo("compliance-primary");
    }

    @Test
    void rejectsUnsafeRetentionAndWorkBounds() {
        assertThatThrownBy(() -> AuditRetentionSettings.from(Map.of("CLEVER_AUDIT_RETENTION_DAYS", "0")))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> AuditRetentionSettings.from(
                        Map.of("CLEVER_AUDIT_RETENTION_DAYS", "30", "CLEVER_AUDIT_RETENTION_BATCH_SIZE", "5001")))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> AuditRetentionSettings.from(
                        Map.of("CLEVER_AUDIT_RETENTION_DAYS", "30", "CLEVER_AUDIT_RETENTION_MAX_BATCHES", "101")))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> AuditRetentionSettings.from(
                        Map.of("CLEVER_AUDIT_RETENTION_DAYS", "30", "CLEVER_AUDIT_RETENTION_INTERVAL_SECONDS", "0")))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> AuditRetentionSettings.from(Map.of(
                        "CLEVER_AUDIT_RETENTION_DAYS", "30",
                        "CLEVER_AUDIT_RETENTION_REQUIRED_ARCHIVE_DESTINATION", "bad destination")))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
