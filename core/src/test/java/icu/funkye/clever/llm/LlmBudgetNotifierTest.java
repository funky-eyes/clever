package icu.funkye.clever.llm;

import com.zaxxer.hikari.HikariDataSource;
import icu.funkye.clever.persistence.jdbc.JdbcLlmUsageStore;
import icu.funkye.clever.upstream.UpstreamTargetPolicy;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class LlmBudgetNotifierTest {
    private static final UpstreamTargetPolicy TARGETS = new UpstreamTargetPolicy(Set.of("127.0.0.1"), false);

    @Test
    void configurationRequiresStorageAndNeverReportsOperatorInput() throws Exception {
        assertThat(LlmBudgetNotifier.configured(null, null, TARGETS, null, null))
                .isNull();
        assertThat(LlmBudgetNotifier.configured(null, null, TARGETS, " ", " ")).isNull();
        assertThatThrownBy(() -> LlmBudgetNotifier.configured(null, null, TARGETS, "", "fixture"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("Budget webhook credentials require a destination");
        var valid = "https://example.invalid/alerts";
        assertThatThrownBy(() -> LlmBudgetNotifier.configured(null, null, TARGETS, valid, null))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("LLM spend storage is unavailable");
        try (var pool = new HikariDataSource()) {
            var store = new JdbcLlmUsageStore(pool).spend();
            for (var secret : List.of("invalid value", "invalid\r\nvalue", "x".repeat(4097))) {
                assertThatThrownBy(() -> LlmBudgetNotifier.configured(store, null, TARGETS, valid, secret))
                        .isInstanceOf(IllegalArgumentException.class)
                        .hasMessage("Invalid budget webhook credential");
            }
            try (var notifier = LlmBudgetNotifier.configured(store, null, TARGETS, valid, "x".repeat(4096))) {
                assertThat(notifier).isNotNull();
            }
        }
        assertThat(LlmBudgetNotifier.validatedEndpoint("http://[::1]:8080")).isEqualTo("http://[::1]:8080");
    }

    @Test
    void invalidDestinationsAreRejectedBeforeScheduling() {
        for (var address : List.of(
                "https://example.invalid/" + "x".repeat(2048),
                "https://example.invalid/a b",
                "/missing-host",
                "https://operator@example.invalid/",
                "https://example.invalid/#fragment",
                "https://example.invalid:0/",
                "https://example.invalid:65536/",
                "http://example.invalid/",
                "ftp://127.0.0.1/")) {
            assertThatThrownBy(() -> LlmBudgetNotifier.validatedEndpoint(address))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessage("Budget webhook destination requires HTTPS or an explicitly allowed loopback")
                    .hasNoCause();
        }
    }
}
