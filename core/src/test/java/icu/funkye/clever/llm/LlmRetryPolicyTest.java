package icu.funkye.clever.llm;

import org.junit.jupiter.api.Test;

import java.net.http.HttpHeaders;
import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class LlmRetryPolicyTest {
    @Test
    void parsesSingleDeltaSecondsOrHttpDateAtTheObservedTime() {
        var now = Instant.parse("2015-10-21T07:27:59Z");
        assertThat(LlmRetryPolicy.retryAfterMillis(headers(List.of("2")), now)).isEqualTo(2000);
        assertThat(LlmRetryPolicy.retryAfterMillis(headers(List.of("Wed, 21 Oct 2015 07:28:00 GMT")), now))
                .isEqualTo(1000);
        assertThat(LlmRetryPolicy.retryAfterMillis(headers(List.of("Wed, 21 Oct 2015 07:27:00 GMT")), now))
                .isZero();
        assertThat(LlmRetryPolicy.retryAfterMillis(headers(List.of("9999999999999999999999999")), now))
                .isEqualTo(Long.MAX_VALUE);
        for (var invalid : List.of(
                List.<String>of(),
                List.of("-1"),
                List.of("1.5"),
                List.of("1", "2"),
                List.of("1, 2"),
                List.of("Wed, 21 Oct 2015 07:28:00 +0100"))) {
            assertThat(LlmRetryPolicy.retryAfterMillis(headers(invalid), now)).isZero();
        }
    }

    private static HttpHeaders headers(List<String> values) {
        return HttpHeaders.of(values.isEmpty() ? Map.of() : Map.of("Retry-After", values), (name, value) -> true);
    }
}
