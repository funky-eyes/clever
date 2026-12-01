package icu.funkye.clever.llm;

import org.junit.jupiter.api.Test;

import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class LlmQuotaPolicyTest {
    @Test
    void fixedWindowsUseUtcEpochAndCeilRetryAfter() {
        var midnight = Instant.parse("2026-12-02T00:00:00Z").toEpochMilli();
        for (var window : LlmQuotaPolicy.Window.values()) {
            assertThat(window.slot(midnight)).isEqualTo(window.slot(midnight - 1) + 1);
            assertThat(window.retryAfter(midnight - 1)).isEqualTo(1);
        }
        assertThat(LlmQuotaPolicy.Window.HOUR.retryAfter(midnight)).isEqualTo(3600);
        assertThat(LlmQuotaPolicy.Window.DAY.retryAfter(midnight)).isEqualTo(86400);
    }

    @Test
    void overnightUsesStartDateAndDaylightSavingUsesLocalClock() {
        var policy = parse(
                """
                {"timezone":"Asia/Shanghai","dates":["2026-12-01"],"start_time":"22:00","end_time":"09:00"},
                {"timezone":"America/New_York","days_of_week":["sun"],"start_time":"01:15","end_time":"01:45"}
                """);
        assertThat(active(policy, "2026-12-01T13:59:59Z")).isTrue();
        assertThat(active(policy, "2026-12-01T14:00:00Z")).isFalse();
        assertThat(active(policy, "2026-12-02T00:59:59Z")).isFalse();
        assertThat(active(policy, "2026-12-02T01:00:00Z")).isTrue();
        // The repeated local hour is suspended in both offsets.
        assertThat(active(policy, "2026-11-01T05:30:00Z")).isFalse();
        assertThat(active(policy, "2026-11-01T06:30:00Z")).isFalse();
        assertThat(active(policy, "2026-11-01T06:45:00Z")).isTrue();
        assertThat(LlmQuotaPolicy.fromJson(policy.toJson().toString())).isEqualTo(policy);
        var gap = parse(
                """
                {"timezone":"America/New_York","days_of_week":["sun"],"start_time":"02:00","end_time":"03:00"}
                """);
        assertThat(active(gap, "2026-03-08T06:59:59Z")).isTrue();
        assertThat(active(gap, "2026-03-08T07:00:00Z")).isTrue();
    }

    @Test
    void rejectsAmbiguousOrInvalidSchedules() {
        for (var window : new String[] {
            """
                {"timezone":"UTC","dates":["2026-12-01"],"days_of_week":["tue"],"start_time":"22:00","end_time":"09:00"}
                """,
            """
                {"timezone":"+08:00","days_of_week":["tue"],"start_time":"22:00","end_time":"09:00"}
                """,
            """
                {"timezone":"UTC","days_of_week":["tue"],"start_time":"24:00","end_time":"09:00"}
                """,
            """
                {"timezone":"UTC","days_of_week":["tue","tue"],"start_time":"09:00","end_time":"24:00"}
                """,
            """
                {"timezone":"UTC","dates":["+12345-12-01"],"start_time":"09:00","end_time":"24:00"}
                """
        }) {
            assertThatThrownBy(() -> parse(window)).isInstanceOf(IllegalArgumentException.class);
        }
    }

    private static LlmQuotaPolicy.Definition parse(String schedules) {
        return LlmQuotaPolicy.fromJson(
                """
                {"name":"weekly","window":"hour","max_requests":3,"schedules":[%s]}
                """
                        .formatted(schedules));
    }

    private static boolean active(LlmQuotaPolicy.Definition definition, String instant) {
        return definition.active(Instant.parse(instant));
    }
}
