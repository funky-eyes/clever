package icu.funkye.clever.audit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

class AuditExportQueryTest {
    @Test
    void normalizesFiltersAndAcceptsPairedCursor() {
        AuditExportQuery query = new AuditExportQuery(
                " u1 ", AuditAction.UPDATE, " gateway ", " g1 ", true,
                100L, 500L, 200L, " a2 ", 250);
        assertThat(query.userId()).isEqualTo("u1");
        assertThat(query.resourceType()).isEqualTo("gateway");
        assertThat(query.resourceId()).isEqualTo("g1");
        assertThat(query.afterTimestamp()).isEqualTo(200L);
        assertThat(query.afterId()).isEqualTo("a2");
    }

    @Test
    void rejectsUnpairedOrOutOfRangeCursor() {
        assertThatThrownBy(() -> new AuditExportQuery(
                null, null, null, null, null, null, 500L, 200L, null, 250))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("provided together");
        assertThatThrownBy(() -> new AuditExportQuery(
                null, null, null, null, null, 100L, 500L, 600L, "a", 250))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("greater than to");
        assertThatThrownBy(() -> new AuditExportQuery(
                null, null, null, null, null, 300L, 500L, 200L, "a", 250))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("less than from");
    }

    @Test
    void rejectsUnboundedPageSizesAndInvalidRange() {
        assertThatThrownBy(() -> new AuditExportQuery(
                null, null, null, null, null, null, 500L, null, null, 501))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("between 1 and 500");
        assertThatThrownBy(() -> new AuditExportQuery(
                null, null, null, null, null, 600L, 500L, null, null, 250))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("from must not be greater than to");
    }
}
