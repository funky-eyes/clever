package icu.funkye.clever.audit;

import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

class AuditQueryTest {
    @Test
    void boundsPaginationAndTimeRange() {
        assertThatThrownBy(() -> AuditQuery.latest(0)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new AuditQuery(null, null, null, null, null, 20L, 10L, 100, 0))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new AuditQuery(null, null, null, null, null, null, null, 100, 100_001))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
