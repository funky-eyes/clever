package icu.funkye.clever.llm;

import icu.funkye.clever.routing.RequestAbortSignal;
import org.junit.jupiter.api.Test;

import java.net.http.HttpHeaders;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;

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

    @Test
    void aDifferentAccountDoesNotInheritTheRejectedAccountsRetryAfter() throws Exception {
        var policy = new LlmRetryPolicy(1, 0, 0, Set.of(429), 1000);
        var throttled = OpenAiApi.Failure.rejectedByProvider(429, 8000);
        var remaining = Duration.ofSeconds(2);
        assertThat(policy.pause(throttled, remaining, RequestAbortSignal.NONE)).isFalse();
        assertThat(policy.pauseWithoutProviderHint(remaining, RequestAbortSignal.NONE))
                .isTrue();
        var delayed = new LlmRetryPolicy(1, 0, 2000, Set.of(429), 1000);
        assertThat(delayed.pauseWithoutProviderHint(remaining, RequestAbortSignal.NONE))
                .isFalse();
    }

    @Test
    void transientProviderStatusesRequireExplicitOptIn() {
        var extra = new LlmRetryPolicy(1, 0, 0, Set.of(409, 425, 500), 0);
        for (int status : List.of(409, 425, 500)) {
            var rejected = OpenAiApi.Failure.rejectedByProvider(status, 0);
            assertThat(extra.permits(rejected)).isTrue();
            assertThat(LlmRetryPolicy.DEFAULT.permits(rejected)).isFalse();
            assertThat(OpenAiApi.refundableRejection(rejected)).isFalse();
        }
    }

    @Test
    void rejectsUnlistedAndOversizedStatusSets() {
        for (var values : List.of("[400]", "[401]", "[403]", "[502]", "[429,429]", "[408,409,425,429,500,503,529]")) {
            org.assertj.core.api.Assertions.assertThatIllegalArgumentException()
                    .isThrownBy(() -> LlmRetryPolicy.fromStorage("{\"retryable_statuses\":" + values + "}"));
        }
    }

    private static HttpHeaders headers(List<String> values) {
        return HttpHeaders.of(values.isEmpty() ? Map.of() : Map.of("Retry-After", values), (name, value) -> true);
    }
}
