package icu.funkye.clever.observability;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class OAuthRuntimeMetricsTest {
    @Test
    void exchangeMetricsDescribeOnlyTheCurrentLocalCache() {
        var metrics = new OAuthRuntimeMetrics();
        metrics.localCacheHit();
        metrics.localSingleFlightWait();
        String exposition = metrics.prometheus();
        assertThat(exposition)
                .contains("clever_oauth_token_exchange_l1_cache_hits_total 1")
                .contains("clever_oauth_token_exchange_l1_singleflight_waits_total 1")
                .doesNotContain("clever_oauth_token_exchange_l2_cache_hits_total")
                .doesNotContain("clever_oauth_token_exchange_lease_acquired_total")
                .doesNotContain("clever_oauth_token_exchange_lease_contended_total")
                .doesNotContain("clever_oauth_token_exchange_negative_cache_hits_total");
    }
}
