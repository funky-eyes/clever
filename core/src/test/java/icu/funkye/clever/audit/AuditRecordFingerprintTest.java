package icu.funkye.clever.audit;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class AuditRecordFingerprintTest {
    @Test
    void fingerprintHasAStableV1GoldenValue() {
        AuditRecord record = record("a1", 200L, "{\"safe\":true}");
        assertThat(AuditRecordFingerprint.sha256(record))
                .isEqualTo("1da2e9f93ea247f69a8ddbc5a9bb3f065279e7603768de7c1732aef1d113e5fe");
    }

    @Test
    void fingerprintChangesWhenImmutableRecordContentChanges() {
        assertThat(AuditRecordFingerprint.sha256(record("a1", 200L, "{\"safe\":true}")))
                .isNotEqualTo(AuditRecordFingerprint.sha256(record("a1", 201L, "{\"safe\":true}")))
                .isNotEqualTo(AuditRecordFingerprint.sha256(record("a1", 200L, "{\"safe\":false}")));
    }

    private static AuditRecord record(String id, long timestamp, String context) {
        return new AuditRecord(
                id,
                timestamp,
                "corr-" + id,
                AuditAction.UPDATE,
                "gateway",
                "g-" + id,
                "gateway-" + id,
                "u1",
                "u1@example.test",
                null,
                "127.0.0.1",
                "test",
                "/gateways/g-" + id,
                "PUT",
                "session",
                "restricted",
                false,
                true,
                null,
                context);
    }
}
